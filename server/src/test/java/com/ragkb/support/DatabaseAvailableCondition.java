package com.ragkb.support;

import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;

/**
 * 数据库不可达时跳过依赖真库的测试类。
 *
 * <h2>为什么需要它,而不是在测试里用 Assumptions</h2>
 * 全部 PostgreSQL 测试共用容器级条件;端口通了之后,连接认证或 SQL 错误都应失败。
 * {@code @SpringBootTest} 需要在容器加载之前判断数据库可用性。
 *
 * <h2>为什么条件是"端口能连通"而不是"能查到表"</h2>
 * 这个判断只为一个目的:区分"没开 Docker"(该跳过)与"库起了但代码有问题"(该红)。
 * 端口通了之后若 schema 或 SQL 有问题,容器照样会失败、构建照样红 —— 那种红是正确的。
 * 反过来,如果把条件写成"能查到某张表",schema 缺失也会被 skip 掉,那就把真缺陷藏起来了。
 *
 * <h2>skip 的代价（被现实打中过一次）</h2>
 * 这个开关让"忘开 Docker"不再毁掉构建，但它同时意味着：<b>库没起时，真库链路上的缺陷会被
 * 一片绿色盖住</b>。曾经发生过一次——刷新令牌的 ORM 类型绑定在真库上必炸，而所有依赖真库的用例
 * 恰好都被 skip，全量报告是 "231 run, 14 skipped, BUILD SUCCESS"。
 *
 * <p>所以补一个硬开关：设 {@code REQUIRE_DB=1}（或 {@code -Drequire.db=1}）时，连不上库直接
 * <b>让容器失败</b>，而不是安静跳过。约定是：<b>推送前至少跑一次带库的全量</b>，
 * CI 里也必须带库跑一次 —— 否则"绿"只代表"跑到的部分没问题"。
 *
 * <h2>为什么用 ExecutionCondition 而不是 @EnabledIf</h2>
 * JUnit 的容器级判断在 Spring 扩展之前求值,所以它能在上下文加载之前拦住这个类。
 * 连接地址与应用的 DB_URL 对齐,默认使用 dev-db.sh 的 5433。
 */
public class DatabaseAvailableCondition implements ExecutionCondition {

    private static final String DEFAULT_PORT = "5433";
    private static final int TIMEOUT_MILLIS = 800;

    @Override
    public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
        URI address = URI.create(databaseUrl().substring("jdbc:".length()));
        int port = address.getPort() == -1 ? 5432 : address.getPort();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(address.getHost(), port), TIMEOUT_MILLIS);
            return ConditionEvaluationResult.enabled("数据库端口 " + port + " 可连通");
        } catch (Exception e) {
            if (requireDatabase()) {
                // 抛出而不是 return disabled:JUnit 会把容器标成失败,正是"要求带库跑"时该有的结果
                throw new IllegalStateException("REQUIRE_DB 已开启,但数据库端口 " + port
                        + " 连不上。这条路径必须在真库上验证(先跑 scripts/dev-db.sh)");
            }
            return ConditionEvaluationResult.disabled(
                    "数据库端口 " + port + " 连不上,跳过依赖真库的测试(先跑 scripts/dev-db.sh)");
        }
    }

    /** 是否要求"必须有库"。环境变量或系统属性任一为真即可,便于本地与 CI 各用各的方式。 */
    static boolean requireDatabase() {
        String env = System.getenv("REQUIRE_DB");
        String property = System.getProperty("require.db");
        return "1".equals(env) || "true".equalsIgnoreCase(env)
                || "1".equals(property) || "true".equalsIgnoreCase(property);
    }

    public static String databaseUrl() {
        String port = System.getenv().getOrDefault("DB_HOST_PORT", DEFAULT_PORT);
        return System.getenv().getOrDefault("DB_URL", "jdbc:postgresql://localhost:" + port + "/rag_kb");
    }
}
