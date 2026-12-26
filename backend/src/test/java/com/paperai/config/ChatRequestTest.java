package com.paperai.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.mock.http.client.MockClientHttpRequest;

import java.io.IOException;
import java.net.URI;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ChatRequestTest {
    private final ObjectMapper json = new ObjectMapper();

    private MockClientHttpRequest post(String path) {
        return new MockClientHttpRequest(HttpMethod.POST, URI.create("https://example.invalid/v1/" + path));
    }

    @Test
    void sendsModifiedBodyOnlyOnceEvenOnTransportFailure() throws Exception {
        byte[] body = json.writeValueAsBytes(Map.of("text", "保留原文", "metadata", Map.of("thinking", true)));
        var calls = new AtomicInteger();
        var request = post("chat/completions");
        request.getHeaders().setContentLength(body.length);
        var failure = new IOException("offline");
        var error = assertThrows(IOException.class, () -> AiConfig.chatRequest(json).intercept(
                request, body, (req, bytes) -> {
                    calls.incrementAndGet();
                    var data = json.readTree(bytes);
                    assertEquals("disabled", data.at("/thinking/type").asText());
                    assertTrue(data.at("/metadata/thinking").asBoolean());
                    assertEquals("保留原文", data.get("text").asText());
                    assertEquals(bytes.length, req.getHeaders().getContentLength());
                    throw failure;
                }));
        assertSame(failure, error);
        assertEquals(1, calls.get());
    }

    @Test
    void leavesExplicitOptionsAndOtherEndpointsAlone() throws Exception {
        byte[] body = json.writeValueAsBytes(Map.of("thinking", Map.of("type", "enabled")));
        AiConfig.chatRequest(json).intercept(post("chat/completions"), body, (req, bytes) -> {
            assertArrayEquals(body, bytes);
            return null;
        });
        byte[] plain = json.writeValueAsBytes(Map.of("input", "测试"));
        AiConfig.chatRequest(json).intercept(post("embeddings"), plain, (req, bytes) -> {
            assertArrayEquals(plain, bytes);
            return null;
        });
    }
}
