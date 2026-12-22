package com.ragkb.qa;

import com.ragkb.auth.AuthPrincipal;
import com.ragkb.auth.JwtTokenProvider;
import com.ragkb.generation.Citation;
import com.ragkb.generation.Evidence;
import com.ragkb.generation.EvidenceEvaluator;
import com.ragkb.support.DatabaseAvailableCondition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "app.auth.secret=test-secret-0123456789abcdef0123456789abcdef")
@ExtendWith(DatabaseAvailableCondition.class)
class QaStreamHttpTest {

    private static final String QUESTION = "断线测试";
    private static final AuthPrincipal OWNER = new AuthPrincipal(501L, "browser-test", "USER", 501L);
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @LocalServerPort
    private int port;

    @Autowired
    private JwtTokenProvider tokenProvider;

    @MockitoBean
    private QaService qaService;

    @Test
    void realHttpDisconnectResumesOriginalTaskAndCanDriveBrowser() throws Exception {
        String token = tokenProvider.issue(OWNER);
        CountDownLatch release = new CountDownLatch(1);
        when(qaService.ask(eq(QUESTION), anyLong(), any())).thenAnswer(invocation -> {
            Consumer<String> delta = invocation.getArgument(2);
            delta.accept("候选答案");
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            delta.accept("后续候选");
            return answer();
        });

        String streamId = null;
        try {
            HttpRequest request = request("/api/qa/stream", token)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"question\":\"" + QUESTION + "\"}"))
                    .build();
            var response = HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
            assertThat(response.statusCode()).isEqualTo(200);
            try (var reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    var match = Pattern.compile("\"streamId\":\"([^\"]+)\"").matcher(line);
                    if (match.find()) streamId = match.group(1);
                    if (line.contains("候选答案")) break;
                }
            }
            assertThat(streamId).isNotNull();
        } finally {
            release.countDown();
        }

        String replay = "";
        for (int attempt = 0; attempt < 20; attempt++) {
            var result = HTTP.send(request("/api/qa/stream/" + streamId + "?lastEventId=2", token).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(result.statusCode()).isEqualTo(200);
            replay = result.body();
            if (replay.contains("event:final")) break;
            Thread.sleep(100);
        }
        assertThat(replay).contains("event:final", "定稿已恢复", "[E1]");
        verify(qaService, times(1)).ask(eq(QUESTION), eq(OWNER.tenantId()), any());

        if ("1".equals(System.getenv("RUN_BROWSER_E2E"))) {
            runBrowser(token);
        }
    }

    private void runBrowser(String token) throws Exception {
        clearInvocations(qaService);
        when(qaService.ask(eq(QUESTION), anyLong(), any())).thenAnswer(invocation -> {
            Consumer<String> delta = invocation.getArgument(2);
            delta.accept("候选答案");
            // 给代理实际切断第一个连接的时间;定稿由原任务继续产生。
            Thread.sleep(2500);
            delta.accept("后续候选");
            return answer();
        });
        Path web = Path.of("..", "web").toAbsolutePath().normalize();
        Path browserLog = Path.of("target", "browser-stream-test.log").toAbsolutePath();
        ProcessBuilder process = new ProcessBuilder("node", "e2e/stream-resume.mjs")
                .directory(web.toFile()).redirectErrorStream(true).redirectOutput(browserLog.toFile());
        process.environment().put("QA_TEST_BACKEND", "http://127.0.0.1:" + port);
        process.environment().put("QA_TEST_TOKEN", token);
        Process browser = process.start();
        try {
            assertThat(browser.waitFor(60, TimeUnit.SECONDS)).isTrue();
            String result = Files.readString(browserLog, StandardCharsets.UTF_8);
            assertThat(browser.exitValue()).as(result).isZero();
            System.out.println(result.strip());
            verify(qaService, times(1)).ask(eq(QUESTION), eq(OWNER.tenantId()), any());
        } finally {
            if (browser.isAlive()) browser.destroyForcibly();
        }
    }

    private HttpRequest.Builder request(String path, String token) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(15)).header("Authorization", "Bearer " + token);
    }

    private static QaAnswer answer() {
        Citation citation = new Citation("E1", new Evidence(1, 1, "测试文档", "示例",
                0, 4, null, null, "测试证据", 0.9));
        return new QaAnswer(QUESTION, QaAnswer.Status.ANSWERED, "定稿已恢复[E1]。", List.of(citation),
                new EvidenceEvaluator.Gate(false, EvidenceEvaluator.Reason.NONE, 0.9, 0.8),
                null, List.of(), 1, 1, false, 10, 5, 10, 5, 1, 2, "test-model", false);
    }
}
