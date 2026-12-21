package com.ragkb.eval;

import com.ragkb.chunk.TokenCounter;
import com.ragkb.common.DotEnv;
import com.ragkb.embedding.DashScopeEmbeddingClient;
import com.ragkb.embedding.EmbeddingClient;
import com.ragkb.embedding.EmbeddingProperties;
import com.ragkb.generation.AnswerGenerator;
import com.ragkb.generation.ChatProperties;
import com.ragkb.generation.DashScopeChatModel;
import com.ragkb.generation.EvidenceEvaluator;
import com.ragkb.generation.PromptBuilder;
import com.ragkb.qa.DocumentTitles;
import com.ragkb.qa.QaAnswer;
import com.ragkb.qa.QaService;
import com.ragkb.retrieval.HybridRetriever;
import com.ragkb.retrieval.JdbcKeywordRetriever;
import com.ragkb.retrieval.RrfFuser;
import com.ragkb.retrieval.VectorRetriever;
import com.ragkb.vector.JdbcVectorStoreRepository;
import com.ragkb.vector.ScoredChunk;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 全链路跑批:检索 → 门控 → 生成 → 引用 → 自检,一次跑出两层指标。
 *
 * <h2>为什么生成层指标要单独一个工具</h2>
 * {@link EvalRunner} 只调检索,不花钱、可以反复跑;这个工具每题要调两次模型,
 * 一次成本换来的是"答案对不对"的证据。两者分开,改检索参数时可以只跑便宜的那个。
 *
 * <h2>四个生成层指标的口径</h2>
 * <ul>
 *   <li><b>引用正确率</b> = 引用到的切片里,同时含该题全部期望词的比例。
 *       分母是引用总条数,不是题目数 —— 一条答案引了三条、其中两条错的,要能体现出来。</li>
 *   <li><b>自检通过率</b> = 自检判定"有材料支撑"的句子 / 参与自检的句子。
 *       名字里刻意不出现"答案准确率":判定者与被测者是同一个模型,它衡量的是
 *       "生成文本有多少通过了自家校验",不是客观正确率。
 *       早先叫"答案支持率",每次输出都得跟一句括号声明才能不被误读 ——
 *       <b>一个需要现场免责声明的指标名就是错的名字</b>,已改。</li>
 *   <li><b>拒答准确率</b> = 文档外问题里被正确拒答的比例。</li>
 *   <li><b>误拒率</b> = 文档内问题里被错误拒答的比例。它和拒答准确率方向相反,
 *       只看其中一个就能把系统调成"全都拒答"或"全都作答"。</li>
 * </ul>
 *
 * <h2>还会打印一张阈值校准表</h2>
 * 每题一行:向量 top-1、关键词覆盖率、最终状态。两个阈值必须从这张表里两组数的
 * 分界处取,而不是拍一个;表要和阈值一起留档,否则日后没人说得清数字怎么来的。
 *
 * 用法:
 * <pre>
 * java -cp ... com.ragkb.eval.AnswerEval [cases.json] [--thresholds=0.45,0.5]
 * </pre>
 */
public final class AnswerEval {

    /**
     * 评估跑批固定用租户 1:语料与用例都属于它。
     * 不跟随登录用户 —— 评估不是"某个人的会话",而是一次离线回归。
     */
    private static final long EVAL_TENANT = 1L;
    // 历史回答质量的发布参考下限;不足时报告真实数字并保持非零退出码。
    private static final double MIN_CITATION_PRECISION = 96.0 / 112;
    private static final double MIN_SELF_CHECK_RATE = 60.0 / 62;

    private static final Path DEFAULT_CASES = Path.of("samples", "eval", "cases.json");
    private static final Path DOT_ENV = Path.of(".env");

    private AnswerEval() {
    }

    /** 单题的记录,既是明细也是校准数据。 */
    private record CaseResult(EvalCase evalCase, QaAnswer answer,
                              double vectorTop1, double keywordCoverage,
                              int citationTotal, int citationCorrect) {
    }

    private record Diagnostic(String id, String draft, String status, String reason, String answer,
                              EvidenceEvaluator.Verdict verdict, List<String> unknownLabels) {
    }

    public static void main(String[] args) throws IOException {
        Path casesPath = DEFAULT_CASES;
        Path diagnosticsPath = null;
        EvidenceEvaluator.Thresholds thresholds = EvidenceEvaluator.Thresholds.calibrated();
        for (String arg : args) {
            if (arg.startsWith("--thresholds=")) {
                String[] parts = arg.substring("--thresholds=".length()).split(",");
                thresholds = new EvidenceEvaluator.Thresholds(
                        Double.parseDouble(parts[0].trim()), Double.parseDouble(parts[1].trim()));
            } else if (arg.startsWith("--diagnostics=")) {
                diagnosticsPath = Path.of(arg.substring("--diagnostics=".length()));
            } else {
                casesPath = Path.of(arg);
            }
        }

        Map<String, String> dotEnv = DotEnv.load(DOT_ENV);
        EvalDataset dataset = EvalDataset.load(casesPath);
        String apiKey = DotEnv.get(dotEnv, "DASHSCOPE_API_KEY", "");
        if (apiKey.isBlank()) {
            System.err.println("缺少 DASHSCOPE_API_KEY:生成层跑批需要调用向量与对话两个接口");
            System.exit(2);
            return;
        }

        JdbcTemplate jdbc = new JdbcTemplate(dataSource(dotEnv));
        Long vectorCount = jdbc.queryForObject("""
                SELECT count(*) FROM chunk_embeddings e
                JOIN document_chunks c ON c.id = e.chunk_id
                JOIN documents d ON d.id = c.document_id
                WHERE d.tenant_id = ? AND e.model = ?
                """, Long.class, EVAL_TENANT, DotEnv.get(dotEnv, "EMBEDDING_MODEL", EmbeddingProperties.DEFAULT_MODEL));
        if (vectorCount == null || vectorCount == 0) {
            throw new IllegalStateException("评估租户缺少当前模型的向量,请先准备原始评估语料");
        }
        EmbeddingClient embeddingClient = embeddingClient(dotEnv, apiKey);
        String embeddingModel = DotEnv.get(dotEnv, "EMBEDDING_MODEL", EmbeddingProperties.DEFAULT_MODEL);
        VectorRetriever vectorRetriever = new VectorRetriever(embeddingClient,
                new JdbcVectorStoreRepository(jdbc, embeddingModel));
        JdbcKeywordRetriever keywordRetriever = new JdbcKeywordRetriever(jdbc, JdbcKeywordRetriever.Mode.TRGM);

        long timeoutMillis = Long.parseLong(DotEnv.get(dotEnv, "RETRIEVAL_TIMEOUT_MS", "3000"));
        // 跑批时单通道超时要比线上宽松:线上要的是响应速度,跑批要的是"这一路的真实结果",
        // 用线上 800ms 会把偶发的慢响应记成降级,指标里就多出一批"通道挂了"
        HybridRetriever hybrid = new HybridRetriever(vectorRetriever, keywordRetriever,
                HybridRetriever.defaultExecutor(), timeoutMillis);

        ChatProperties chatProperties = chatProperties(dotEnv, apiKey);
        DashScopeChatModel chatModel = new DashScopeChatModel(chatProperties);
        DocumentTitles titles = documentTitles(jdbc);

        QaService service = new QaService(hybrid, new RrfFuser(), new PromptBuilder(new TokenCounter()),
                new AnswerGenerator(chatModel), new EvidenceEvaluator(thresholds), chatModel, titles, 20);

        System.out.printf("评估集 %s(%d 条),阈值 相似度≥%.2f 或 覆盖率≥%.2f%n",
                casesPath, dataset.cases().size(),
                thresholds.minVectorSimilarity(), thresholds.minKeywordCoverage());
        System.out.printf("%-6s %-6s %6s %6s %6s  %s%n", "用例", "应拒答", "top1", "覆盖率", "状态", "说明");
        System.out.println("-".repeat(96));

        List<CaseResult> results = new ArrayList<>();
        List<Diagnostic> diagnostics = new ArrayList<>();
        for (EvalCase evalCase : dataset.cases()) {
            StringBuilder draft = new StringBuilder();
            QaAnswer answer = service.ask(evalCase.question(), EVAL_TENANT, draft::append);
            double top1 = answer.gate().vectorTop1();
            double coverage = answer.gate().keywordCoverage();
            int total = answer.citations().size();
            int correct = countCorrectCitations(evalCase, answer);
            results.add(new CaseResult(evalCase, answer, top1, coverage, total, correct));
            if (diagnosticsPath != null && (answer.status() == QaAnswer.Status.FAILED
                    || (evalCase.shouldRefuse() != (answer.status() == QaAnswer.Status.REFUSED))
                    || correct < total)) {
                diagnostics.add(new Diagnostic(evalCase.id(), draft.toString(), answer.status().name(),
                        answer.reason().name(), answer.text(), answer.verdict(), answer.unknownLabels()));
            }
            System.out.printf("%-6s %-7s %6.3f %7.3f %-7s %s%n",
                    evalCase.id(), evalCase.shouldRefuse() ? "是" : "否", top1, coverage,
                    answer.status(), describe(evalCase, answer, correct, total));
        }

        Metrics metrics = compute(results);
        System.out.println();
        System.out.println("---- 生成层指标 ----");
        System.out.printf("  引用正确率   %.4f  (%d/%d 条引用命中期望词)%n",
                metrics.citationPrecision, metrics.correctCitations, metrics.totalCitations);
        System.out.printf("  自检通过率   %.4f  (保留 %d/%d 句;判定者与被测者是同一个模型)%n",
                metrics.answerSupportRate, metrics.keptSentences, metrics.judgedSentences);
        System.out.printf("  拒答准确率   %.4f  (%d/%d 条文档外问题被正确拒答)%n",
                metrics.refusalAccuracy, metrics.correctRefusals, metrics.outOfScope);
        System.out.printf("  误拒率       %.4f  (%d/%d 条文档内问题被错误拒答)%n",
                metrics.falseRefusalRate, metrics.falseRefusals, metrics.inScope);
        System.out.printf("  编造编号次数 %d(应恒为 0;不为 0 说明提示词需要收紧)%n", metrics.unknownLabels);
        if (metrics.unavailableCases > 0) {
            System.out.printf("  自检不可用   %d 题(已从通过率分母中剔除 —— 没跑成不等于通过)%n",
                    metrics.unavailableCases);
        }
        if (metrics.degradedCases > 0) {
            System.out.printf("  通道故障     %d 题(已从拒答指标中剔除 —— 检索不完整不能算模型表现)%n",
                    metrics.degradedCases);
        }
        if (metrics.failedCases > 0) {
            System.out.printf("  问答失败     %d 题(本次评估未通过)%n", metrics.failedCases);
        }
        System.out.printf("  自检执行     %d 题,最终失败 %d,输出异常 %d(其中序号异常 %d)%n",
                metrics.checkedCases, metrics.unavailableCases, metrics.invalidOutputCases, metrics.invalidIndexCases);
        System.out.printf("  自检恢复     %d/%d 题,恢复率 %.4f%n", metrics.recoveredCases, metrics.retriedCases,
                ratio(metrics.recoveredCases, metrics.retriedCases));
        System.out.printf("  发布门槛     引用正确率≥%.4f,自检通过率≥%.4f,文档外全拒且文档内无误拒、无失败及降级%n",
                MIN_CITATION_PRECISION, MIN_SELF_CHECK_RATE);
        System.out.println("  发布评估     " + (metrics.passed() ? "通过" : "未通过"));
        System.out.printf("  用量         生成 %d + 自检 %d = %d token,耗时 %.1f 秒%n",
                metrics.totalTokens - metrics.selfCheckTokens, metrics.selfCheckTokens,
                metrics.totalTokens, metrics.totalMillis / 1000.0);
        if (diagnosticsPath != null) {
            // 只按显式参数落本地,便于定位误拒/错引;原始候选文本不进入常规评估摘要。
            Files.writeString(diagnosticsPath, tools.jackson.databind.json.JsonMapper.builder().build()
                    .writerWithDefaultPrettyPrinter().writeValueAsString(diagnostics), StandardOpenOption.CREATE_NEW);
        }
        System.exit(metrics.passed() ? 0 : 1);
    }

    /**
     * 单题里"引对了"的条数。
     *
     * <h2>跨段落用例为什么不能逐条判</h2>
     * 跨段落的答案本就由两个切片共同支撑,而 {@code EvalCase.matches} 要求同一条切片里
     * 同时含全部期望词 —— 拿它逐条判,这类用例的正确引用数<b>结构上恒为 0</b>,
     * 引用正确率会被系统性拉低,而且看起来像"模型引错了"。
     * 所以跨段落改成按题判:引用集合的并集覆盖全部期望词时,这一题的引用全记正确。
     */
    private static int countCorrectCitations(EvalCase evalCase, QaAnswer answer) {
        if (answer.citations().isEmpty()) {
            return 0;
        }
        if (evalCase.type() == EvalCaseType.MULTI_HOP) {
            boolean covered = evalCase.expectedKeywords().stream()
                    .allMatch(keyword -> answer.citations().stream()
                            .anyMatch(citation -> citation.content().contains(keyword)));
            return covered ? answer.citations().size() : 0;
        }
        int correct = 0;
        for (var citation : answer.citations()) {
            if (evalCase.matches(citation.content())) {
                correct++;
            }
        }
        return correct;
    }

    /** 单题一行的说明文字,失败原因要能一眼看出是"拒了不该拒的"还是"引了不该引的"。 */
    private static String describe(EvalCase evalCase, QaAnswer answer, int correct, int total) {
        if (answer.verdict() != null && answer.verdict().unavailable()) {
            return "自检不可用(定稿未发布)";
        }
        if (answer.status() == QaAnswer.Status.FAILED) {
            return "调用或通道故障";
        }
        if (evalCase.shouldRefuse()) {
            return answer.status() == QaAnswer.Status.REFUSED
                    ? "正确拒答(" + answer.reason() + ")"
                    : "应拒答却作答了";
        }
        if (answer.status() == QaAnswer.Status.REFUSED) {
            return "误拒(" + answer.reason() + ")";
        }
        if (total == 0) {
            return "作答但没有任何引用";
        }
        return "引用 " + correct + "/" + total + " 命中";
    }

    private record Metrics(double citationPrecision, int correctCitations, int totalCitations,
                           double answerSupportRate, int keptSentences, int judgedSentences,
                           double refusalAccuracy, int correctRefusals, int outOfScope,
                           double falseRefusalRate, int falseRefusals, int inScope,
                           int unknownLabels, int totalTokens, long totalMillis, int degradedCases,
                           int unavailableCases, int selfCheckTokens, int failedCases,
                           int checkedCases, int invalidOutputCases, int invalidIndexCases, int retriedCases,
                           int recoveredCases) {

        /** 两个阈值下的硬性验收:文档外全拒、文档内 0 误拒。 */
        boolean passed() {
            return outOfScope > 0 && correctRefusals == outOfScope && falseRefusals == 0
                    && failedCases == 0 && degradedCases == 0
                    && citationPrecision >= MIN_CITATION_PRECISION
                    && answerSupportRate >= MIN_SELF_CHECK_RATE;
        }
    }

    private static Metrics compute(List<CaseResult> results) {
        int totalCitations = 0;
        int correctCitations = 0;
        int judged = 0;
        int kept = 0;
        int outOfScope = 0;
        int correctRefusals = 0;
        int inScope = 0;
        int falseRefusals = 0;
        int unknown = 0;
        int tokens = 0;
        long millis = 0;
        int degraded = 0;
        int unavailable = 0;
        int selfCheckTokens = 0;
        int failed = 0;
        int checked = 0;
        int invalidOutput = 0;
        int invalidIndex = 0;
        int retried = 0;
        int recovered = 0;

        for (CaseResult result : results) {
            QaAnswer answer = result.answer();
            if (answer.status() == QaAnswer.Status.FAILED) {
                failed++;
            }
            totalCitations += result.citationTotal();
            correctCitations += result.citationCorrect();
            unknown += answer.unknownLabels().size();
            tokens += answer.totalTokens();
            millis += answer.totalMillis();
            if (answer.verdict() != null) {
                selfCheckTokens += answer.verdict().checkTokens();
                EvidenceEvaluator.CheckStats stats = answer.verdict().checkStats();
                if (stats.attempts() > 0) checked++;
                if (stats.invalidOutputs() > 0) invalidOutput++;
                if (stats.invalidIndexOutputs() > 0) invalidIndex++;
                if (stats.attempts() > 1) retried++;
                if (answer.verdict().checkRetrySucceeded()) recovered++;
                if (answer.verdict().unavailable()) {
                    // 自检没跑成 = 我们并不知道这些句子有没有支撑。
                    // 记成"全部通过"会让支持率从 0.96 涨到 1.00,而且从输出上看不出来 ——
                    // 与已经修掉的 BUG-11(通道故障记成拒答)是同一类错误
                    unavailable++;
                } else if (answer.verdict().countsTowardSupportRate()) {
                    judged += answer.verdict().kept() + answer.verdict().dropped();
                    kept += answer.verdict().kept();
                }
            }
            // 有一路降级的题不进拒答指标:那一道的检索结果不完整,把它的拒答/误拒
            // 记进准确率,等于把通道故障算成模型表现。单列一行,让"这次跑得不干净"可见
            if (answer.degraded()) {
                degraded++;
            } else if (result.evalCase().shouldRefuse()) {
                outOfScope++;
                if (answer.status() == QaAnswer.Status.REFUSED) {
                    correctRefusals++;
                }
            } else {
                inScope++;
                if (answer.status() == QaAnswer.Status.REFUSED) {
                    falseRefusals++;
                }
            }
        }
        return new Metrics(
                ratio(correctCitations, totalCitations), correctCitations, totalCitations,
                ratio(kept, judged), kept, judged,
                ratio(correctRefusals, outOfScope), correctRefusals, outOfScope,
                ratio(falseRefusals, inScope), falseRefusals, inScope,
                unknown, tokens, millis, degraded, unavailable, selfCheckTokens, failed,
                checked, invalidOutput, invalidIndex, retried, recovered);
    }

    private static double ratio(int numerator, int denominator) {
        return denominator == 0 ? 0 : (double) numerator / denominator;
    }

    /** 标题来自 documents 表;查不到时给占位,而不是让 "null" 混进提示词。 */
    private static DocumentTitles documentTitles(JdbcTemplate jdbc) {
        Map<Long, String> cache = new HashMap<>();
        jdbc.query("SELECT id, original_name FROM documents",
                rs -> {
                    cache.put(rs.getLong("id"), rs.getString("original_name"));
                });
        // 评估只跑租户 1,所以这里不需要再判归属;接口签名保留 tenant 是为了与线上同源
        return (documentId, tenantId) -> cache.getOrDefault(documentId, "文档#" + documentId);
    }

    private static ChatProperties chatProperties(Map<String, String> env, String apiKey) {
        ChatProperties defaults = ChatProperties.defaults();
        return new ChatProperties(
                apiKey,
                DotEnv.get(env, "CHAT_MODEL", defaults.model()),
                DotEnv.get(env, "CHAT_ENDPOINT", defaults.endpoint()),
                defaults.temperature(), defaults.maxTokens(), defaults.timeoutSeconds(), defaults.maxAttempts());
    }

    private static EmbeddingClient embeddingClient(Map<String, String> env, String apiKey) {
        EmbeddingProperties defaults = EmbeddingProperties.defaults();
        return new DashScopeEmbeddingClient(new EmbeddingProperties(
                apiKey,
                DotEnv.get(env, "EMBEDDING_MODEL", defaults.model()),
                defaults.dimension(),
                defaults.batchSize(),
                DotEnv.get(env, "EMBEDDING_ENDPOINT", defaults.endpoint()),
                defaults.timeoutSeconds(),
                defaults.maxAttempts()));
    }

    private static DriverManagerDataSource dataSource(Map<String, String> env) {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(DotEnv.get(env, "DB_URL", "jdbc:postgresql://localhost:5433/rag_kb"));
        dataSource.setUsername(DotEnv.get(env, "DB_USERNAME", "postgres"));
        dataSource.setPassword(DotEnv.get(env, "DB_PASSWORD", "rag123456"));
        return dataSource;
    }

}
