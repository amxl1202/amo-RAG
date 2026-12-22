package com.ragkb.generation;

import com.ragkb.chunk.TokenCounter;
import com.ragkb.vector.ScoredChunk;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 两阶段拒答。
 *
 * 这里最要紧的不是"会不会拒答",而是<b>拒错方向</b>:阶段一判错会误拒真问题,
 * 阶段二判错会放过编造的句子。两种错在指标上分别记为误拒率与引用正确率,
 * 但都被算成"模型效果差",因此必须在单测层面分开钉住。
 */
class EvidenceEvaluatorTest {

    private final TokenCounter counter = new TokenCounter();
    private final EvidenceEvaluator evaluator =
            new EvidenceEvaluator(new EvidenceEvaluator.Thresholds(0.45, 0.5));

    private static ScoredChunk chunk(long id, double score) {
        return new ScoredChunk(id, 1L, "第" + id + "条证据的正文。", "第一章", 0, 10, null, null, score);
    }

    private Prompt prompt() {
        List<Evidence> evidences = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            evidences.add(new Evidence(i, 9, "笔记.md", "第三章", 0, 10, null, null,
                    "第" + i + "条证据的正文。", 0.8 - i * 0.01));
        }
        return new PromptBuilder(counter).build("混合检索为什么不能直接相加?", evidences);
    }

    /** 按脚本回答自检提问的模型。 */
    private static final class ScriptedChecker implements ChatModel {
        private final String output;
        private final List<String> received = new ArrayList<>();

        ScriptedChecker(String output) {
            this.output = output;
        }

        @Override
        public ChatResponse complete(String systemPrompt, String userPrompt) {
            received.add(userPrompt);
            return new ChatResponse(output, "checker", 50, 10, 5);
        }
    }

    private static ChatModel failingChecker() {
        return (system, user) -> {
            throw new ChatException("自检接口 503", true);
        };
    }

    // ---------------------------------------------------------------- 阶段一

    @Test
    @DisplayName("两路都空:直接拒答,不调模型")
    void noHitsRefuses() {
        EvidenceEvaluator.Gate gate = evaluator.gate(
                new EvidenceEvaluator.RetrievalSignals(List.of(), List.of(), false, false, 0));

        assertThat(gate.refuse()).isTrue();
        assertThat(gate.reason()).isEqualTo(EvidenceEvaluator.Reason.NO_HITS);
    }

    @Test
    @DisplayName("相似度达标就不拒,即便关键词一路没命中")
    void strongSimilarityPasses() {
        EvidenceEvaluator.Gate gate = evaluator.gate(new EvidenceEvaluator.RetrievalSignals(
                List.of(chunk(1, 0.72)), List.of(), false, false, 10));

        assertThat(gate.refuse()).isFalse();
        assertThat(gate.reason()).isEqualTo(EvidenceEvaluator.Reason.NONE);
    }

    @Test
    @DisplayName("相似度不达标但关键词覆盖高:也不拒 —— 专有名词靠字面命中")
    void strongKeywordCoveragePasses() {
        EvidenceEvaluator.Gate gate = evaluator.gate(new EvidenceEvaluator.RetrievalSignals(
                List.of(chunk(1, 0.30)), List.of(chunk(2, 9.0)), false, false, 10));

        assertThat(gate.refuse()).isFalse();
        assertThat(gate.keywordCoverage()).isCloseTo(0.9, org.assertj.core.api.Assertions.within(1e-9));
    }

    @Test
    @DisplayName("两条判据都不达标才拒,并带上实测分数便于排查")
    void weakEvidenceRefuses() {
        EvidenceEvaluator.Gate gate = evaluator.gate(new EvidenceEvaluator.RetrievalSignals(
                List.of(chunk(1, 0.31)), List.of(chunk(2, 2.0)), false, false, 10));

        assertThat(gate.refuse()).isTrue();
        assertThat(gate.reason()).isEqualTo(EvidenceEvaluator.Reason.WEAK_EVIDENCE);
        assertThat(gate.vectorTop1()).isEqualTo(0.31);
        assertThat(gate.keywordCoverage()).isEqualTo(0.2);
    }

    @Test
    @DisplayName("关键词覆盖率用词长之和做分母,与检索的打分口径一致")
    void keywordMaxScoreMatchesRetrieverScoring() {
        // "HNSW 与 IVFFlat 的核心差别" → 抽词后长度之和,只断言为正且随问题变化
        double shortQuestion = EvidenceEvaluator.maxKeywordScore("HNSW");
        double longQuestion = EvidenceEvaluator.maxKeywordScore("HNSW 与 IVFFlat 的核心差别在哪里");

        assertThat(shortQuestion).isPositive();
        assertThat(longQuestion).isGreaterThan(shortQuestion);
    }

    @Test
    @DisplayName("阈值越界直接报错 —— 0~1 之外的阈值意味着单位用错了")
    void thresholdRangeIsValidated() {
        assertThatThrownBy(() -> new EvidenceEvaluator.Thresholds(1.5, 0.5))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new EvidenceEvaluator.Thresholds(0.5, -0.1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---------------------------------------------------------------- 阶段二

    @Test
    @DisplayName("模型自己拒答时不再自检 —— 没有句子可判,再调一次只是白花钱")
    void modelRefusalSkipsSelfCheck() {
        ParsedAnswer parsed = new CitationParser().parse(PromptBuilder.INSUFFICIENT, prompt());
        ScriptedChecker checker = new ScriptedChecker("{\"unsupported\":[],\"conflict\":false}");

        EvidenceEvaluator.Verdict verdict = evaluator.verify(prompt(), parsed, checker);

        assertThat(verdict.refuse()).isTrue();
        assertThat(verdict.reason()).isEqualTo(EvidenceEvaluator.Reason.MODEL_INSUFFICIENT);
        assertThat(checker.received).isEmpty();
    }

    @Test
    @DisplayName("自检全部通过:原答案保留,编号不丢")
    void allSupportedKeepsAnswer() {
        ParsedAnswer parsed = new CitationParser().parse("第一句[E1]。第二句[E2]。", prompt());

        EvidenceEvaluator.Verdict verdict = evaluator.verify(prompt(), parsed,
                new ScriptedChecker("{\"unsupported\":[],\"conflict\":false}"));

        assertThat(verdict.refuse()).isFalse();
        assertThat(verdict.kept()).isEqualTo(2);
        assertThat(verdict.dropped()).isZero();
        assertThat(verdict.text()).contains("[E1]").contains("[E2]");
    }

    @Test
    @DisplayName("剔除无支撑的句子,其余保留")
    void unsupportedSentenceIsDropped() {
        ParsedAnswer parsed = new CitationParser().parse("有支撑[E1]。编的[E2]。", prompt());

        EvidenceEvaluator.Verdict verdict = evaluator.verify(prompt(), parsed,
                new ScriptedChecker("{\"unsupported\":[2],\"conflict\":false}"));

        assertThat(verdict.refuse()).isFalse();
        assertThat(verdict.text()).contains("有支撑").doesNotContain("编的");
        assertThat(verdict.dropped()).isEqualTo(1);
        assertThat(verdict.kept()).isEqualTo(1);
    }

    @Test
    @DisplayName("全部被剔除则整体拒答")
    void allUnsupportedRefuses() {
        ParsedAnswer parsed = new CitationParser().parse("甲[E1]。乙[E2]。", prompt());

        EvidenceEvaluator.Verdict verdict = evaluator.verify(prompt(), parsed,
                new ScriptedChecker("{\"unsupported\":[1,2],\"conflict\":false}"));

        assertThat(verdict.refuse()).isTrue();
        assertThat(verdict.reason()).isEqualTo(EvidenceEvaluator.Reason.UNSUPPORTED);
        assertThat(verdict.text()).isEqualTo(PromptBuilder.INSUFFICIENT);
    }

    @Test
    @DisplayName("自检调用失败时封存未验证答案,保留故障及可重试状态")
    void selfCheckFailureHasNoPublishableAnswer() {
        ParsedAnswer parsed = new CitationParser().parse("甲[E1]。", prompt());

        EvidenceEvaluator.Verdict verdict = evaluator.verify(prompt(), parsed, failingChecker());

        assertThat(verdict.refuse()).isFalse();
        assertThat(verdict.unavailable()).isTrue();
        assertThat(verdict.reason()).isEqualTo(EvidenceEvaluator.Reason.CHECK_UNAVAILABLE);
        assertThat(verdict.text()).isEmpty();
        assertThat(verdict.keptLabels()).isEmpty();
        assertThat(verdict.retryable()).isTrue();
        assertThat(verdict.checkStats().attempts()).isEqualTo(1);
    }

    @Test
    @DisplayName("自检输出不可解析时同样降级,而不是把所有句子判成无支撑")
    void unparsableSelfCheckDegrades() {
        ParsedAnswer parsed = new CitationParser().parse("甲[E1]。", prompt());

        EvidenceEvaluator.Verdict verdict = evaluator.verify(prompt(), parsed,
                new ScriptedChecker("我觉得都挺好的"));

        assertThat(verdict.refuse()).isFalse();
        assertThat(verdict.unavailable()).isTrue();
    }

    @Test
    @DisplayName("越界的句子序号使自检失效")
    void outOfRangeIndexInvalidatesCheck() {
        ParsedAnswer parsed = new CitationParser().parse("甲[E1]。", prompt());

        EvidenceEvaluator.Verdict verdict = evaluator.verify(prompt(), parsed,
                new ScriptedChecker("{\"unsupported\":[7,0,-1],\"conflict\":false}"));

        assertThat(verdict.refuse()).isFalse();
        assertThat(verdict.unavailable()).isTrue();
        assertThat(verdict.kept()).isZero();
        assertThat(verdict.checkStats()).isEqualTo(new EvidenceEvaluator.CheckStats(2, 2, 2));
    }

    @Test
    @DisplayName("自检提示词里带上材料与逐句文本,但句子不带编号")
    void selfCheckPromptCarriesMaterialsWithoutMarkers() {
        ParsedAnswer parsed = new CitationParser().parse("甲[E1]。", prompt());
        ScriptedChecker checker = new ScriptedChecker("{\"unsupported\":[],\"conflict\":false}");

        evaluator.verify(prompt(), parsed, checker);

        assertThat(checker.received).hasSize(1);
        assertThat(checker.received.get(0))
                .contains("[E1] 《笔记.md》")
                .contains("1. 甲")
                .contains("声明的来源: [E1]");
        assertThat(checker.received.get(0)).doesNotContain("1. 甲[E1]");
    }

    @Test
    void declaredSourceIsPresentedBeforeOtherConflictContext() {
        Prompt prompt = prompt();
        ParsedAnswer parsed = new CitationParser().parse("事实[E3]。", prompt);
        ScriptedChecker checker = new ScriptedChecker("{\"unsupported\":[],\"conflict\":false}");
        evaluator.verify(prompt, parsed, checker);
        String review = checker.received.getFirst();
        assertThat(review.indexOf("[E3] 《笔记.md》")).isLessThan(review.indexOf("[E1] 《笔记.md》"));
        assertThat(review).contains("第1条证据", "第2条证据", "第3条证据", "声明的来源: [E3]");
        assertThat(review.split("第3条证据的正文", -1)).hasSize(2);
    }

    @Test
    @DisplayName("自检输出带代码块围栏也能解析")
    void selfCheckOutputToleratesFence() {
        ParsedAnswer parsed = new CitationParser().parse("甲[E1]。乙[E2]。", prompt());

        EvidenceEvaluator.Verdict verdict = evaluator.verify(prompt(), parsed,
                new ScriptedChecker("```json\n{\"unsupported\": [2],\"conflict\":false}\n```"));

        assertThat(verdict.refuse()).isFalse();
        assertThat(verdict.kept()).isEqualTo(1);
    }

    @Test
    @DisplayName("两路都降级且为空:原因是通道故障,不是'材料里没有'")
    void bothChannelsDownIsNotANormalRefusal() {
        EvidenceEvaluator.Gate gate = evaluator.gate(
                new EvidenceEvaluator.RetrievalSignals(List.of(), List.of(), true, true, 10));

        assertThat(gate.refuse()).isTrue();
        assertThat(gate.reason())
                .as("把服务故障记成拒答,会让拒答准确率虚高")
                .isEqualTo(EvidenceEvaluator.Reason.CHANNELS_DOWN);
    }

    @Test
    @DisplayName("只有一路降级且为空:仍按'没找到'处理,因为另一路是正常的")
    void singleChannelDownStaysNoHits() {
        EvidenceEvaluator.Gate gate = evaluator.gate(
                new EvidenceEvaluator.RetrievalSignals(List.of(), List.of(), true, false, 10));

        assertThat(gate.reason()).isEqualTo(EvidenceEvaluator.Reason.NO_HITS);
    }

    @Test
    @DisplayName("材料自相矛盾:整题拒答并说明原因,而不是挑一段作答")
    void contradictoryMaterialsRefuse() {
        ParsedAnswer parsed = new CitationParser().parse("阈值取 0.35 比较稳妥[E1]。", prompt());
        ScriptedChecker checker = new ScriptedChecker("{\"unsupported\":[],\"conflict\":true}");

        EvidenceEvaluator.Verdict verdict = evaluator.verify(prompt(), parsed, checker);

        assertThat(verdict.refuse()).isTrue();
        assertThat(verdict.reason()).isEqualTo(EvidenceEvaluator.Reason.CONTRADICTORY_EVIDENCE);
        assertThat(verdict.text())
                .as("拒答文案要说清是'材料打架',不能含糊成'材料不足'")
                .isEqualTo(EvidenceEvaluator.CONTRADICTORY);
        assertThat(verdict.keptLabels()).isEmpty();
    }

    @Test
    @DisplayName("缺少 conflict 字段无法证明材料无冲突")
    void missingConflictFieldInvalidatesCheck() {
        ParsedAnswer parsed = new CitationParser().parse("阈值取 0.35 比较稳妥[E1]。", prompt());
        ScriptedChecker checker = new ScriptedChecker("{\"unsupported\":[]}");

        EvidenceEvaluator.Verdict verdict = evaluator.verify(prompt(), parsed, checker);

        assertThat(verdict.refuse()).isFalse();
        assertThat(verdict.reason()).isEqualTo(EvidenceEvaluator.Reason.CHECK_UNAVAILABLE);
        assertThat(verdict.unavailable()).isTrue();
        assertThat(verdict.checkTokens()).isEqualTo(120);
        assertThat(checker.received).hasSize(2);
    }

    @Test
    @DisplayName("conflict 必须是 JSON 布尔值")
    void conflictMustBeBoolean() {
        ParsedAnswer parsed = new CitationParser().parse("甲[E1]。", prompt());
        EvidenceEvaluator.Verdict verdict = evaluator.verify(prompt(), parsed,
                new ScriptedChecker("{\"unsupported\":[],\"conflict\":\"false\"}"));
        assertThat(verdict.unavailable()).isTrue();
        assertThat(verdict.text()).isEmpty();
    }

    @Test
    @DisplayName("拒绝重复字段和连接在一起的多个 JSON 对象")
    void ambiguousCheckOutputIsRejected() {
        ParsedAnswer parsed = new CitationParser().parse("甲[E1]。", prompt());
        for (String malformed : List.of(
                "{\"unsupported\":[],\"conflict\":true,\"conflict\":false}",
                "{\"unsupported\":[],\"conflict\":false} {}")) {
            EvidenceEvaluator.Verdict verdict = evaluator.verify(prompt(), parsed, new ScriptedChecker(malformed));
            assertThat(verdict.unavailable()).isTrue();
            assertThat(verdict.text()).isEmpty();
        }
    }

    @Test
    @DisplayName("即使模型自检通过,无有效引用的句子也不能发布")
    void uncitedSentencesAreDropped() {
        ParsedAnswer parsed = new CitationParser().parse("甲[E1]。无引用。假编号[E9]。", prompt());
        EvidenceEvaluator.Verdict verdict = evaluator.verify(prompt(), parsed,
                new ScriptedChecker("{\"unsupported\":[],\"conflict\":false}"));
        assertThat(verdict.text()).isEqualTo("甲[E1]。");
        assertThat(verdict.kept()).isEqualTo(1);
        assertThat(verdict.dropped()).isEqualTo(2);
    }

    @Test
    @DisplayName("整段没有合法引用时直接拒答")
    void noValidCitationSkipsCheck() {
        ParsedAnswer parsed = new CitationParser().parse("甲[E9]。", prompt());
        ScriptedChecker checker = new ScriptedChecker("{\"unsupported\":[],\"conflict\":false}");
        EvidenceEvaluator.Verdict verdict = evaluator.verify(prompt(), parsed, checker);
        assertThat(verdict.refuse()).isTrue();
        assertThat(verdict.reason()).isEqualTo(EvidenceEvaluator.Reason.UNSUPPORTED);
        assertThat(checker.received).isEmpty();
        assertThat(verdict.checkStats().attempts()).isZero();
    }

    @Test
    @DisplayName("缺字段或越界时只重跑自检,并累计失败与恢复两次的用量")
    void checkRetryRecoversAndCountsTokens() {
        ParsedAnswer parsed = new CitationParser().parse("甲[E1]。", prompt());
        for (String malformed : List.of("{\"unsupported\":[]}", "{\"unsupported\":[9],\"conflict\":false}")) {
            List<String> calls = new ArrayList<>();
            ChatModel checker = (system, user) -> {
                calls.add(user);
                String output = calls.size() == 1 ? malformed : "{\"unsupported\":[],\"conflict\":false}";
                return new ChatResponse(output, "checker", 50, 10, 5);
            };
            EvidenceEvaluator.Verdict verdict = evaluator.verify(prompt(), parsed, checker);
            assertThat(verdict.text()).isEqualTo("甲[E1]。");
            assertThat(verdict.unavailable()).isFalse();
            assertThat(verdict.checkRetrySucceeded()).isTrue();
            assertThat(verdict.checkStats().attempts()).isEqualTo(2);
            assertThat(verdict.checkStats().invalidOutputs()).isEqualTo(1);
            assertThat(verdict.checkStats().invalidIndexOutputs()).isEqualTo(malformed.contains("9") ? 1 : 0);
            assertThat(verdict.checkTokens()).isEqualTo(120);
            assertThat(calls.get(1)).contains("上一轮校验结果无效", "声明的来源: [E1]");
        }
    }

    @Test
    void recoveredCheckCanStillRefuseContradictoryEvidence() {
        ParsedAnswer parsed = new CitationParser().parse("甲[E1]。", prompt());
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        ChatModel checker = (system, user) -> new ChatResponse(
                calls.incrementAndGet() == 1 ? "无效" : "{\"unsupported\":[],\"conflict\":true}",
                "checker", 10, 5, 1);
        EvidenceEvaluator.Verdict verdict = evaluator.verify(prompt(), parsed, checker);
        assertThat(verdict.refuse()).isTrue();
        assertThat(verdict.reason()).isEqualTo(EvidenceEvaluator.Reason.CONTRADICTORY_EVIDENCE);
        assertThat(verdict.checkRetrySucceeded()).isTrue();
    }
}
