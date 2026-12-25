package eai.adapter.in;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import eai.flow.AccountingFlow;
import eai.flow.AccountingResult;
import eai.flow.OrderFlow;
import eai.flow.OrderResult;
import eai.flow.OrderResult.Code;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/** HTTP 요청을 받아 흐름에 넘기고 결과를 JSON으로 답한다. 주소와 상태 코드의 정본은 docs/api.md다. */
public final class HttpApi {

    private static final Logger LOG = Logger.getLogger(HttpApi.class.getName());
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final int MAX_BODY_BYTES = 5 * 1024 * 1024;

    // HttpServer에는 시간 제한을 넣는 메서드가 없고, 처음 쓸 때 이 시스템 속성을 한 번만 읽는다.
    private static final String BODY_TIME_LIMIT = "sun.net.httpserver.maxReqTime";
    private static final String BODY_SECONDS = "30";

    private record Response(int status, Map<String, Object> body) {
    }

    private final HttpServer server;
    private final ExecutorService threads;
    private final OrderFlow orders;
    private final AccountingFlow accounting;

    private HttpApi(HttpServer server, ExecutorService threads, OrderFlow orders, AccountingFlow accounting) {
        this.server = server;
        this.threads = threads;
        this.orders = orders;
        this.accounting = accounting;
    }

    /** 요청을 받기 시작한다. port가 0이면 비어 있는 포트를 고른다. */
    public static HttpApi start(int port, int threadCount, OrderFlow orders, AccountingFlow accounting)
            throws IOException {
        if (System.getProperty(BODY_TIME_LIMIT) == null) {
            System.setProperty(BODY_TIME_LIMIT, BODY_SECONDS);
        }
        HttpServer server;
        try {
            // 인증이 없으므로 이 컴퓨터에서만 접속하게 한다.
            server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 0);
        } catch (IOException e) {
            throw new IOException("HTTP 포트를 열 수 없습니다: " + port, e);
        }
        HttpApi api = new HttpApi(server, Executors.newFixedThreadPool(threadCount), orders, accounting);
        server.setExecutor(api.threads);
        server.createContext("/", api::handle);
        server.start();
        return api;
    }

    public int port() {
        return server.getAddress().getPort();
    }

    /**
     * 받은 요청이 응답까지 마치기를 limit까지 기다린 뒤 닫는다. 그 사이에 새로 온 요청은 HttpServer가 연결을 끊는다.
     * 이력을 쓰는 스레드를 중단시키면 H2가 파일을 닫아 버리므로 shutdownNow()를 쓰지 않는다.
     */
    public void close(Duration limit) {
        threads.shutdown();
        try {
            if (!threads.awaitTermination(limit.toMillis(), TimeUnit.MILLISECONDS)) {
                LOG.warning("처리 중인 요청이 제한 시간 안에 끝나지 않아 기다리지 않고 종료합니다.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String txId = UUID.randomUUID().toString();
        byte[] body;
        try {
            body = readBody(exchange.getRequestBody());
        } catch (IOException e) {
            // 잘린 본문도 올바른 XML일 수 있다. 처리하지 않고 다시 던지면 HttpServer가 응답 없이 연결을 닫는다.
            LOG.warning(txId + " HTTP 본문을 끝까지 받지 못해 처리하지 않았습니다.");
            throw e;
        }

        Response response;
        try {
            response = route(txId, exchange, body);
        } catch (RuntimeException e) {
            LOG.log(Level.SEVERE, txId + " HTTP 요청을 처리하다 예상하지 못한 오류가 났습니다.", e);
            response = error(500, txId, "INTERNAL_ERROR", "예상하지 못한 오류가 났습니다.");
        }
        send(exchange, response);
    }

    /**
     * 제한보다 크면 제한을 1바이트 넘긴 만큼만 돌려준다.
     * 나머지도 읽어서 버린다. 읽지 않고 닫으면 보내던 쪽은 연결 오류만 보고 응답을 받지 못한다.
     */
    private static byte[] readBody(InputStream in) throws IOException {
        byte[] body = in.readNBytes(MAX_BODY_BYTES + 1);
        in.transferTo(OutputStream.nullOutputStream());
        return body;
    }

    private Response route(String txId, HttpExchange exchange, byte[] body) {
        return switch (exchange.getRequestURI().getPath()) {
            case "/orders" -> exchange.getRequestMethod().equals("POST")
                    ? receiveOrders(txId, exchange.getRequestURI().getRawQuery(), body)
                    : methodNotAllowed(txId, exchange, "POST");
            case "/accounting-files" -> exchange.getRequestMethod().equals("POST")
                    ? toResponse(accounting.send())
                    : methodNotAllowed(txId, exchange, "POST");
            default -> rejected(404, txId, "NOT_FOUND", "없는 주소입니다.");
        };
    }

    private Response receiveOrders(String txId, String query, byte[] body) {
        if (body.length > MAX_BODY_BYTES) {
            return rejected(413, txId, "BODY_TOO_LARGE", "본문이 5MB를 넘습니다.");
        }
        Optional<Boolean> force = readForce(query);
        if (force.isEmpty()) {
            return rejected(400, txId, "INVALID_PARAMETER", "force는 true나 false만 쓸 수 있습니다.");
        }
        return toResponse(orders.receive(body, force.get()));
    }

    /** 값이 잘못됐거나 여러 번 나오면 빈 값. force=true는 새로 저장하게 하므로 추측하지 않는다. */
    private static Optional<Boolean> readForce(String query) {
        List<String> found = new ArrayList<>();
        for (String parameter : query == null ? new String[0] : query.split("&")) {
            if (parameter.equals("force") || parameter.startsWith("force=")) {
                found.add(parameter);
            }
        }
        if (found.isEmpty() || found.equals(List.of("force=false"))) {
            return Optional.of(false);
        }
        return found.equals(List.of("force=true")) ? Optional.of(true) : Optional.empty();
    }

    private static Response toResponse(OrderResult result) {
        int status = switch (result.code()) {
            case SAVED -> 201;
            case INVALID_XML, NO_VALID_ITEM -> 400;
            case DUPLICATE_REQUEST -> 409;
            case ORDER_SAVE_FAILED, ORDER_ID_EXHAUSTED, RESULT_UNKNOWN, HISTORY_MISMATCH, INTERNAL_ERROR -> 500;
            case HISTORY_UNAVAILABLE -> 503;
        };
        if (result.code() == Code.SAVED) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("txId", result.txId());
            body.put("alreadySaved", result.alreadySaved());
            body.put("savedCount", result.orderIds().size());
            body.put("orderIds", result.orderIds());
            body.put("excluded", result.excluded());
            return new Response(status, body);
        }

        Response response = error(status, result.txId(), result.code().name(), result.message());
        if (result.code() == Code.NO_VALID_ITEM) {
            response.body().put("excluded", result.excluded());
        }
        if (result.code() == Code.DUPLICATE_REQUEST) {
            response.body().put("previousTxId", result.previousTxId());
            response.body().put("orderIds", result.orderIds());
        }
        return response;
    }

    private static Response toResponse(AccountingResult result) {
        int status = switch (result.code()) {
            case SENT -> 201;
            case NO_ORDER -> 200;
            case ACCOUNTING_IN_PROGRESS -> 409;
            case ORDER_READ_FAILED, INTERNAL_ERROR -> 500;
            case FTP_UPLOAD_FAILED, FTP_RESULT_UNKNOWN -> 502;
        };
        if (status >= 400) {
            return error(status, result.txId(), result.code().name(), result.message());
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("txId", result.txId());
        body.put("fileName", result.fileName());
        body.put("orderCount", result.orderCount());
        return new Response(status, body);
    }

    private static Response methodNotAllowed(String txId, HttpExchange exchange, String allowed) {
        exchange.getResponseHeaders().set("Allow", allowed);
        return rejected(405, txId, "METHOD_NOT_ALLOWED", "지원하지 않는 메서드입니다.");
    }

    /** 흐름까지 가지 않아 이력이 없는 요청. 응답의 txId로 찾을 수 있게 로그에 남긴다. */
    private static Response rejected(int status, String txId, String code, String message) {
        LOG.info(txId + " HTTP " + code);
        return error(status, txId, code, message);
    }

    private static Response error(int status, String txId, String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("txId", txId);
        body.put("code", code);
        body.put("message", message);
        return new Response(status, body);
    }

    private static void send(HttpExchange exchange, Response response) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        // 제외 목록은 수십만 건일 수 있다. 전부 메모리에 만들지 않도록 길이를 정하지 않고(0) 만드는 대로 보낸다.
        try {
            if (exchange.getRequestMethod().equals("HEAD")) {
                // HEAD의 응답에는 본문이 없어야 한다. -1은 본문이 없다는 뜻이다.
                exchange.sendResponseHeaders(response.status(), -1);
                return;
            }
            exchange.sendResponseHeaders(response.status(), 0);
            try (OutputStream out = exchange.getResponseBody()) {
                JSON.writeValue(out, response.body());
            }
        } catch (IOException e) {
            LOG.warning(response.body().get("txId") + " HTTP 처리는 끝났지만 응답을 보내지 못했습니다.");
            throw e;
        }
    }
}
