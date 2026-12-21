package com.ragkb.generation;

import com.ragkb.retrieval.QueryTerms;
import com.ragkb.vector.ScoredChunk;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * 证据评估与两阶段拒答。
 *
 * <h2>为什么两阶段</h2>
 * 拒答发生在两个不同的时刻,代价也完全不同:
 * <ul>
 *   <li><b>阶段一(检索后)</b>:证据明显不够,直接返回"查不到",<b>省掉一次模型调用</b>。
 *       这一阶段只能看检索分数,判错了会误拒 —— 误拒比编造更让人恼火,所以阈值要保守。</li>
 *   <li><b>阶段二(生成后)</b>:模型已经答了,逐句检查每句话有没有材料支撑,
 *       把无支撑的句子剔掉;整段都被剔掉就整体拒答。这一阶段能看到答案,
 *       能抓住"检索看起来像、但材料其实不支持"的情况。</li>
 * </ul>
 * 只做阶段一会漏掉"检索命中但答非所问",只做阶段二则每次提问都白花一次模型调用。
 *
 * <h2>为什么阶段一不能直接拿融合分比阈值</h2>
 * 融合结果是 RRF 分,数量级约 {@code 1/(k+rank)},对 k=60 而言满分也就 0.0327×2。
 * 拿它跟 0.5 这样的相似度阈值比,阈值永远不触发,拒答看起来"完全失效"。
 * 能比阈值的只有<b>向量通道的原始余弦相似度</b>,所以这里只取向量通道的 top-1。
 *
 * <h2>为什么还要看关键词通道</h2>
 * 本项目的语料是中文技术笔记,实测纯向量通道的 MRR 反而最差(59 条评估集上 0.7657 对 0.8320,
 * 见 {@code docs/eval-baseline.md}):专有名词靠字面就能命中,而语义向量会把"意思相近"的片段挤上来。
 * 只看相似度会把"关键词精准命中、但语义相似度不高"的问题误拒掉,
 * 所以再加一条"问题词被覆盖的比例"作为第二判据 —— 两条都不达标才拒。
 *
 * <h2>阈值从哪来</h2>
 * 两个阈值都不能拍。做法是:对评估集里每道题记录向量 top-1 与关键词覆盖率,
 * 看文档内问题与文档外问题两组数是否分得开,取两组之间留有余量的位置。
 * 校准工具输出的表必须随阈值一起留档,否则半年后没人说得清 0.35 是怎么来的。
 * 当前值见 {@link Thresholds#calibrated()} 的注释。
 */
public class EvidenceEvaluator {

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    /** 材料自相矛盾时的固定答复:说清"为什么不能答",而不是含糊地说"材料不足"。 */
    public static final String CONTRADICTORY = "材料中对这个问题存在互相矛盾的说法,无法给出唯一答案。";


    /**
     * 阶段一的两个阈值。
     *
     * @param minVectorSimilarity 向量通道 top-1 余弦相似度下限
     * @param minKeywordCoverage  关键词通道 top-1 对问题词的覆盖率下限(0~1)
     */
    public record Thresholds(double minVectorSimilarity, double minKeywordCoverage) {

        public Thresholds {
            if (minVectorSimilarity < 0 || minVectorSimilarity > 1) {
                throw new IllegalArgumentException("相似度阈值应在 0~1: " + minVectorSimilarity);
            }
            if (minKeywordCoverage < 0 || minKeywordCoverage > 1) {
                throw new IllegalArgumentException("关键词覆盖率阈值应在 0~1: " + minKeywordCoverage);
            }
        }

        /**
         * 从评估集反推得到的值,依据写在 {@code docs/eval-baseline.md} 的校准表里。
         *
         * <h2>为什么是两个"很低"的数</h2>
         * 59 条用例实测:文档内问题的向量 top-1 落在 0.559~0.789,文档外落在 0.555~0.688
         * —— <b>两组完全重叠,不存在能把它们分开的阈值</b>。关键词覆盖率同样重叠
         * (文档内 0.125~0.926,文档外 0.083~0.417)。
         * 所以这里的取值不是"分界点",而是"单条判据都不会误拒本评估集任何一题"的下界:
         * 相似度 0.35 低于全部 59 题的最低值 0.555,覆盖率 0.12 低于文档内最低值 0.125。
         *
         * 含义必须说清:在当前语料上<b>阶段一不会触发</b>,拒答实际由模型自述材料不足
         * 与阶段二自检承担。阶段一保留下来只做"检索彻底失败"的兜底(例如库里没数据、
         * 两路都返回无关片段)。要让它真正承担拒答职责,得先换一个能分开两组的信号,
         * 而不是继续在这个信号上挪阈值。
         */
        public static Thresholds calibrated() {
            return new Thresholds(0.35, 0.12);
        }
    }

    /**
     * 检索阶段能拿到的全部信号。
     *
     * @param vectorHits      向量通道命中(降级时为空)
     * @param keywordHits     关键词通道命中(降级时为空)
     * @param vectorDegraded  向量通道是否超时或异常
     * @param keywordDegraded 关键词通道是否超时或异常
     * @param keywordMaxScore 关键词通道的理论满分,用于把原始分归一到 0~1
     */
    public record RetrievalSignals(
            List<ScoredChunk> vectorHits,
            List<ScoredChunk> keywordHits,
            boolean vectorDegraded,
            boolean keywordDegraded,
            double keywordMaxScore) {

        public RetrievalSignals {
            vectorHits = List.copyOf(vectorHits);
            keywordHits = List.copyOf(keywordHits);
        }

        /** 向量通道 top-1 相似度;无命中记 0。 */
        public double vectorTop1() {
            return vectorHits.isEmpty() ? 0 : vectorHits.get(0).score();
        }

        /** 关键词通道 top-1 覆盖率;无命中或满分未知时记 0。 */
        public double keywordCoverage() {
            if (keywordHits.isEmpty() || keywordMaxScore <= 0) {
                return 0;
            }
            return Math.min(1.0, keywordHits.get(0).score() / keywordMaxScore);
        }

        public boolean anyDegraded() {
            return vectorDegraded || keywordDegraded;
        }
    }

    /** 阶段一的判定原因。带上原因才能统计"拒答是被谁触发的"。 */
    public enum Reason {
        /** 不该拒答。 */
        NONE,
        /** 两路都没命中。 */
        NO_HITS,
        /** 两路都超时或异常,且都没有结果 —— 这是通道故障,不是"材料里没有"。 */
        CHANNELS_DOWN,
        /** 两条判据都没达标。 */
        WEAK_EVIDENCE,
        /** 模型自己说材料不足。 */
        MODEL_INSUFFICIENT,
        /** 逐句自检把每一句都剔光了。 */
        UNSUPPORTED,
        /**
         * 材料里对同一个问题存在互相矛盾的说法。
         *
         * <p>这是 RAG 最容易装作没看见的一种情况:检索到了两段都"有支撑"的材料,
         * 但它们结论相反(比如一处说阈值 0.35、另一处说 0.5)。此时按相似度挑一段作答,
         * 用户会被误导得更彻底 —— 因为他看到的是"有引用、有依据"的答案。
         * 正确做法是把冲突摆出来并拒绝给唯一结论。
         */
        CONTRADICTORY_EVIDENCE,
        /** 自检本身失败,无法验证答案;问答层将其记为服务故障。 */
        CHECK_UNAVAILABLE
    }

    /**
     * 阶段一的结论。
     *
     * @param refuse         是否应当直接拒答
     * @param reason         原因
     * @param vectorTop1     本次向量 top-1,记进日志与报告
     * @param keywordCoverage 本次关键词覆盖率
     */
    public record Gate(boolean refuse, Reason reason, double vectorTop1, double keywordCoverage) {
    }

    /** 记录逻辑自检次数与输出错误;传输层重试仍由模型客户端负责。 */
    public record CheckStats(int attempts, int invalidOutputs, int invalidIndexOutputs) {
        public static final CheckStats NONE = new CheckStats(0, 0, 0);
    }

    /**
     * 阶段二的结论。
     *
     * @param refuse      最终是否拒答
     * @param reason      原因
     * @param text        可以展示的答案文本;拒答时是拒答固定串
     * @param dropped     被剔除的句子数
     * @param kept        保留的句子数
     * @param unavailable 自检调用失败。此时没有可发布的定稿,也不能计为业务拒答
     * @param keptLabels  留下来的句子携带的编号。<b>调用方必须用它过滤引用列表</b>:
     *                    展示文本是被删剩的句子,而引用列表若来自原答案,就会出现
     *                    "面板里挂着一个正文中已经找不到的编号"
     * @param checkPromptTokens     所有收到用量的自检调用的输入 token
     * @param checkCompletionTokens 自检调用的输出 token
     * @param retryable 自检故障是否适合重新尝试
     */
    public record Verdict(
            boolean refuse,
            Reason reason,
            String text,
            int dropped,
            int kept,
            boolean unavailable,
            java.util.Set<String> keptLabels,
            int checkPromptTokens,
            int checkCompletionTokens,
            boolean retryable,
            CheckStats checkStats) {

        public Verdict {
            keptLabels = java.util.Set.copyOf(keptLabels);
        }

        /** 自检的 token 总量:成本口径要含这一次调用,否则报告里的用量会少算近一半。 */
        public int checkTokens() {
            return checkPromptTokens + checkCompletionTokens;
        }

        public boolean checkRetrySucceeded() {
            return checkStats.attempts() > 1 && !unavailable;
        }

        /** 这一题是否该计入"自检通过率":自检没跑成、或整题被拒,都不该进分母。 */
        public boolean countsTowardSupportRate() {
            return !unavailable && !refuse;
        }
    }

    private final Thresholds thresholds;

    public EvidenceEvaluator(Thresholds thresholds) {
        this.thresholds = thresholds == null ? Thresholds.calibrated() : thresholds;
    }

    public Thresholds thresholds() {
        return thresholds;
    }

    /**
     * 阶段一:检索后判断证据是否明显不够。
     *
     * @param signals 两路命中与降级标记
     */
    public Gate gate(RetrievalSignals signals) {
        if (signals.vectorHits().isEmpty() && signals.keywordHits().isEmpty()) {
            // 两路全空有两种成因,必须分开:语料里真没有(正常拒答),或两路都超时/异常(服务故障)。
            // 混成一种的后果不是代码错,而是指标错 —— 跑批会把通道故障记成"正确拒答",
            // 数据库抖一下,拒答准确率就虚高,而且从数字上完全看不出来。
            boolean bothDown = signals.vectorDegraded() && signals.keywordDegraded();
            return new Gate(true, bothDown ? Reason.CHANNELS_DOWN : Reason.NO_HITS, 0, 0);
        }
        double similarity = signals.vectorTop1();
        double coverage = signals.keywordCoverage();
        if (similarity >= thresholds.minVectorSimilarity()
                || coverage >= thresholds.minKeywordCoverage()) {
            return new Gate(false, Reason.NONE, similarity, coverage);
        }
        return new Gate(true, Reason.WEAK_EVIDENCE, similarity, coverage);
    }

    /**
     * 关键词通道的理论满分:问题抽出词的词长之和。
     *
     * 与 {@code JdbcKeywordRetriever} 的打分口径一致(命中词按词长加权求和),
     * 所以两者相除就是"问题里的概念被这条切片覆盖了多少"。口径必须对齐 ——
     * 用词数而不是词长去除,覆盖率会随词的构成漂移。
     */
    public static double maxKeywordScore(String question) {
        return QueryTerms.extract(question).stream().mapToInt(String::length).sum();
    }

    /**
     * 阶段二:逐句检查答案有无材料支撑。
     *
     * 模型已经拒答时不再自检:它说的是"材料中没有",而自检要判的对象是句子,
     * 没有句子可判,再调一次只是白花钱。
     *
     * @param prompt   本次提示词(编号表与材料都在里面)
     * @param answer   已解析的答案
     * @param checker  自检用的模型调用
     */
    public Verdict verify(Prompt prompt, ParsedAnswer answer, ChatModel checker) {
        if (answer == null || prompt == null) {
            throw new IllegalArgumentException("自检需要提示词与已解析的答案");
        }
        if (answer.sentences().isEmpty()) {
            return new Verdict(true, Reason.MODEL_INSUFFICIENT, PromptBuilder.INSUFFICIENT,
                    0, 0, false, java.util.Set.of(), 0, 0, false, CheckStats.NONE);
        }
        if (AnswerGenerator.looksLikeRefusal(answer.raw())) {
            return new Verdict(true, Reason.MODEL_INSUFFICIENT, PromptBuilder.INSUFFICIENT,
                    0, 0, false, java.util.Set.of(), 0, 0, false, CheckStats.NONE);
        }

        List<ParsedSentence> judgeable = answer.sentences().stream().filter(s -> !s.blank()).toList();
        if (judgeable.stream().noneMatch(ParsedSentence::cited)) {
            return new Verdict(true, Reason.UNSUPPORTED, PromptBuilder.INSUFFICIENT,
                    judgeable.size(), 0, false, java.util.Set.of(), 0, 0, false, CheckStats.NONE);
        }
        CheckResult check = null;
        ChatException failure = null;
        int attempts = 0;
        int invalidOutputs = 0;
        int invalidIndexOutputs = 0;
        int promptTokens = 0;
        int completionTokens = 0;
        String correction = "";
        // 一次格式恢复预算。完整重判相同材料与句子,避免凭上一份不完整 JSON 猜测结论。
        while (attempts < 2) {
            attempts++;
            try {
                ChatResponse response = askUnsupported(prompt, judgeable, checker, correction);
                promptTokens += response.promptTokens();
                completionTokens += response.completionTokens();
                check = parseCheck(response.content(), judgeable.size());
                break;
            } catch (CheckFormatException e) {
                failure = e;
                invalidOutputs++;
                if (e.invalidIndex) {
                    invalidIndexOutputs++;
                }
                correction = e.getMessage();
            } catch (ChatException e) {
                // complete 已按传输层策略重试,再套一层会放大超时与成本。
                failure = e;
                break;
            }
        }
        CheckStats stats = new CheckStats(attempts, invalidOutputs, invalidIndexOutputs);
        if (check == null) {
            return new Verdict(false, Reason.CHECK_UNAVAILABLE, "",
                    0, 0, true, java.util.Set.of(),
                    promptTokens, completionTokens, failure.retryable(), stats);
        }

        if (check.conflict()) {
            // 冲突优先于"删掉几句继续答":删句只能解决"没支撑",解决不了"两种说法打架"
            return new Verdict(true, Reason.CONTRADICTORY_EVIDENCE, CONTRADICTORY,
                    judgeable.size(), 0, false, java.util.Set.of(),
                    promptTokens, completionTokens, false, stats);
        }

        List<ParsedSentence> kept = new ArrayList<>();
        for (int i = 0; i < judgeable.size(); i++) {
            if (judgeable.get(i).cited() && !check.unsupported().contains(i + 1)) {
                kept.add(judgeable.get(i));
            }
        }
        if (kept.isEmpty()) {
            return new Verdict(true, Reason.UNSUPPORTED, PromptBuilder.INSUFFICIENT,
                    judgeable.size(), 0, false, java.util.Set.of(), promptTokens, completionTokens, false, stats);
        }
        StringBuilder text = new StringBuilder();
        for (ParsedSentence sentence : kept) {
            // 用 text 而不是 plain:编号要留给前端,非法编号在解析阶段已经删掉
            text.append(sentence.text());
        }
        return new Verdict(false, Reason.NONE, text.toString().strip(),
                judgeable.size() - kept.size(), kept.size(), false,
                labelsOf(kept), promptTokens, completionTokens, false, stats);
    }

    /**
     * 问模型"哪些句子没有材料支撑",返回句子序号(1 基)。
     *
     * <h2>为什么只让它输出"不支持"的名单</h2>
     * 若要求逐句给出"支持/不支持",模型漏答一句就等于没判 —— 而漏答是常态。
     * 只让列举不支持的句子,漏答的语义变成"支持",这与"宁可少删"的取舍一致:
     * 误删一句真答案比漏删一句无支撑的话更糟,前者用户直接看不到答案。
     *
     * @throws ChatException 调用失败或返回不可解析 —— 由调用方决定降级方式
     */
    private ChatResponse askUnsupported(Prompt prompt, List<ParsedSentence> sentences, ChatModel checker,
                                        String correction) {
        StringBuilder numbered = new StringBuilder();
        for (int i = 0; i < sentences.size(); i++) {
            ParsedSentence sentence = sentences.get(i);
            numbered.append(i + 1).append(". ")
                    .append(sentence.plain().strip().replaceFirst("^\\d{1,3}\\.\\s+", "")).append('\n')
                    .append("   声明的来源: ").append(labelsOf(List.of(sentence))).append('\n');
        }
        String systemPrompt = """
                你是严格的审稿人。你做两件事:
                1) 判断给定句子能否由其「声明的来源」对应的材料直接支撑。优先阅读该句所声明编号的原文,这些材料集中排列在前。编号只用于定位材料,编号本身不是证据。
                   必须由这些来源提供该句全部事实。允许不改变事实的同义转述、简洁归纳、列表或表格中的对应值以及问答句式转换。
                   例如材料明确列出 PDF / DOCX 时,“支持 PDF 和 DOCX”有依据。材料只提到其中一种时,包含另一种的陈述没有依据。
                   缺少来源、仅由其他材料支持、需要额外知识或推测才能成立的句子均列入 unsupported。
                2) 判断与当前问题相关的材料是否存在互相矛盾的说法 —— 不同段落对同一件事给出相反结论,
                   或给出两个无法同时成立的数值。仅当材料与材料之间冲突时才算;句子与材料冲突属于第 1 项。
                只输出 JSON,不要输出任何解释、前后缀或代码块标记。
                格式:{"unsupported":[2,5],"conflict":false}
                unsupported 只能填待判定句子的实际序号;conflict 必须为 JSON 布尔值。
                全部都有支撑且材料无冲突时输出 {"unsupported":[],"conflict":false}。
                """;
        String userPrompt = "材料:\n" + checkMaterials(prompt, sentences)
                + "\n\n原问题:\n" + prompt.question()
                + "\n\n待判定句子:\n" + numbered
                + "请输出没有材料支撑的句子序号,以及材料是否自相矛盾。";
        if (!correction.isEmpty()) {
            userPrompt += "\n上一轮校验结果无效（" + correction + "）。请重新审查全部材料和 "
                    + sentences.size() + " 个句子,仅输出一个包含 unsupported 与 conflict 的有效 JSON 对象。";
        }

        return checker.complete(systemPrompt, userPrompt);
    }

    /** 将答案实际引用的材料放在前面,其余材料仍用于矛盾检测。每份切片只拼一次。 */
    private static String checkMaterials(Prompt prompt, List<ParsedSentence> sentences) {
        var declared = labelsOf(sentences);
        StringBuilder cited = new StringBuilder("已声明来源的原文（依据校验）:\n");
        StringBuilder remaining = new StringBuilder("其他检索材料（问题相关的矛盾校验）:\n");
        for (Citation citation : prompt.citations()) {
            StringBuilder section = declared.contains(citation.label()) ? cited : remaining;
            section.append(PromptBuilder.renderBlock(citation)).append("\n\n");
        }
        return cited.toString() + remaining;
    }

    private record CheckResult(TreeSet<Integer> unsupported, boolean conflict) {
    }

    private static final class CheckFormatException extends ChatException {
        private final boolean invalidIndex;

        CheckFormatException(String message, boolean invalidIndex) {
            super(message, true);
            this.invalidIndex = invalidIndex;
        }
    }

    /** 容忍 Markdown 围栏,但要求完整且类型正确的自检结果。 */
    private static CheckResult parseCheck(String content, int sentenceCount) {
        TreeSet<Integer> result = new TreeSet<>();
        if (content == null || content.isBlank()) {
            throw new CheckFormatException("自检返回空内容", false);
        }
        int start = content.indexOf('{');
        int end = content.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw new CheckFormatException("自检输出不是 JSON", false);
        }
        JsonNode json;
        try {
            json = JSON.readTree(content.substring(start, end + 1));
        } catch (RuntimeException e) {
            throw new CheckFormatException("自检输出不是有效 JSON", false);
        }
        JsonNode indexes = json.get("unsupported");
        JsonNode conflict = json.get("conflict");
        if (indexes == null || !indexes.isArray() || conflict == null || !conflict.isBoolean()) {
            throw new CheckFormatException("自检输出缺少有效的 unsupported 或 conflict 字段", false);
        }
        for (JsonNode index : indexes) {
            if (!index.isIntegralNumber() || !index.canConvertToInt()
                    || index.intValue() < 1 || index.intValue() > sentenceCount) {
                throw new CheckFormatException("自检输出包含无效的句子序号", true);
            }
            result.add(index.intValue());
        }
        return new CheckResult(result, conflict.booleanValue());
    }

    /** 汇总一批句子里出现过的编号(去重)。 */
    private static java.util.Set<String> labelsOf(List<ParsedSentence> sentences) {
        java.util.Set<String> labels = new java.util.LinkedHashSet<>();
        for (ParsedSentence sentence : sentences) {
            for (Citation citation : sentence.citations()) {
                labels.add(citation.label());
            }
        }
        return labels;
    }

}
