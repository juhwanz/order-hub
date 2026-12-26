package eai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eai.config.AppConfig;
import eai.local.FreePorts;
import eai.local.LocalFtpServer;
import eai.local.LocalTables;
import eai.local.SampleOrders;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * docs/testing.md의 "정합성 대조". 프로그램을 따로 띄워 HTTP로만 쓰고, 여러 시점에 강제로 끝낸다.
 * 정확한 시점마다의 동작은 OrderFlowCrashTest와 ShipmentFlowCrashTest가 확인한다. 여기서는 전체를 이어 붙인 결과를 본다.
 */
class LocalScenarioTest {

    private static final byte[] XML = SampleOrders.eucKr();
    private static final int VALID_ITEMS = 63;
    private static final List<String> ORDER_IDS =
            IntStream.rangeClosed(1, VALID_ITEMS).mapToObj("A%03d"::formatted).toList();
    private static final ObjectMapper JSON = new ObjectMapper();

    private record OrderRow(String itemId, String address, String status) {
    }

    private record ShipmentRow(String orderId, String itemId, String address) {
    }

    @TempDir
    Path dir;

    private int port;
    private AppConfig config;
    private Process program;
    private HttpClient http;

    @BeforeEach
    void prepare() throws Exception {
        writeConfig();
        config = AppConfig.load(new String[0], dir);
        LocalTables.openOrders(config.orderDb()).close();
        LocalTables.openShipments(config.shipmentDb()).close();
    }

    @AfterEach
    void killProgram() throws Exception {
        if (program != null) {
            program.destroyForcibly().waitFor();
        }
    }

    @Test
    void 여러_시점에_강제로_끝내도_주문과_배송과_회계_파일이_서로_맞는다() throws Exception {
        try (LocalFtpServer ftp = LocalFtpServer.start(config.ftp())) {
            // 주문 저장 중
            startProgram();
            killWhileSendingBody();
            assertEquals(0, orders().size(), "본문을 다 받지 못한 요청은 저장하지 않아야 한다");

            killAfterResending("RECEIVE");
            killAfterResending("RESERVE_ID");

            // 배송 전달 중
            for (int target : new int[] {10, 25, 40}) {
                startProgram();
                sendXml();
                waitUntil("배송 " + target + "건", () -> countSuccess("UPDATE_STATUS") >= target);
                kill();
                long shipped = orders().values().stream().filter(order -> order.status().equals("SHIPPED")).count();
                // 커밋한 배송이 사라져도 처음부터 다시 전달하면 마지막 결과는 맞는다. 도중에 끊긴 것인지 따로 확인한다.
                assertTrue(shipped >= target && shipped < VALID_ITEMS, target + "건을 전달한 뒤 끝냈는데 " + shipped + "건");
            }

            // 끊긴 요청을 마지막으로 다시 보내고, 남은 배송이 끝나면 회계 파일을 만든다.
            startProgram();
            HttpResponse<String> resent = sendXml().get(30, TimeUnit.SECONDS);
            assertTrue(resent.statusCode() == 201 || resent.statusCode() == 409, resent.body());
            assertEquals(ORDER_IDS, texts(JSON.readTree(resent.body()).get("orderIds")));
            waitUntil("모든 배송", () -> ordersWithShipmentHistory() == VALID_ITEMS);
            HttpResponse<String> accounting = requestAccountingFile().get(30, TimeUnit.SECONDS);
            assertEquals(201, accounting.statusCode(), accounting.body());

            assertNoPrivateData("이력", history("SUCCESS") + history("FAIL") + history("SKIP") + history("UNKNOWN"));
            stop();
            assertNoPrivateData("로그", logs());
            assertFalse(logs().contains(config.applicant().name()), "로그에 지원자 이름이 있습니다.");

            Map<String, OrderRow> orders = orders();
            assertEquals(ORDER_IDS, List.copyOf(orders.keySet()));
            assertEquals(ORDER_IDS, List.copyOf(shipments().keySet()));
            assertEquals(1, ftp.files().size());
            String fileName = JSON.readTree(accounting.body()).get("fileName").textValue();
            assertEquals(ORDER_IDS, orderIdsIn(ftp.files().get(fileName)));
            // 배송의 상품과 주소는 끝낼 때마다 assertConsistent()가 비교한다.
            assertTrue(orders.values().stream().allMatch(order -> order.status().equals("SHIPPED")));
        }
    }

    /** left는 끝낸 직후 FTP에 있어야 할 파일 수. 시점이 의도대로 만들어졌는지 확인한다. */
    @ParameterizedTest
    @CsvSource({"false, 0", "true, 1"})
    void 회계_파일을_올리다_강제로_끝나도_다시_요청하면_새_파일이_온전하고_주문은_그대로다(boolean uploaded, int left)
            throws Exception {
        try (LocalFtpServer ftp = LocalFtpServer.start(config.ftp())) {
            startProgram();
            assertEquals(201, sendXml().get(30, TimeUnit.SECONDS).statusCode());
            waitUntil("모든 배송", () -> countSuccess("UPDATE_STATUS") == VALID_ITEMS);
            AtomicBoolean killed = new AtomicBoolean();
            ftp.intercept("STOR", real -> (command, session) -> {
                boolean first = killed.compareAndSet(false, true);
                if (!first || uploaded) {
                    real.handleCommand(command, session);
                }
                if (first) {
                    // 이 연결의 다음 명령에 답하기 전이라, 프로그램은 올린 결과를 확인하지 못하고 죽는다.
                    program.destroyForcibly().waitFor();
                }
            });

            requestAccountingFile();
            assertTrue(program.waitFor(30, TimeUnit.SECONDS), "파일을 올리지 않았습니다.");
            assertEquals(left, ftp.files().size());
            assertConsistent();
            Map<String, OrderRow> before = orders();

            startProgram();
            // 올라갔는지 모르는 파일은 성공으로 남지 않아, 회계팀이 이력에서 구분할 수 있다.
            assertEquals(1, countSuccess("CREATE_FILE"));
            assertEquals(0, countSuccess("UPLOAD_FTP"));
            // 어떤 파일이 남았을 수 있는지 이력에서 찾을 수 있다.
            List<String> unknown = items("UNKNOWN").filter(item -> item.get("step").textValue().equals("UPLOAD_FTP"))
                    .map(item -> item.get("refValue").textValue()).toList();
            assertEquals(1, unknown.size());
            if (uploaded) {
                assertEquals(ftp.files().keySet(), Set.copyOf(unknown));
            }
            HttpResponse<String> retried = requestAccountingFile().get(30, TimeUnit.SECONDS);
            assertEquals(201, retried.statusCode(), retried.body());
            stop();

            assertEquals(left + 1, ftp.files().size());
            String fileName = JSON.readTree(retried.body()).get("fileName").textValue();
            assertEquals(ORDER_IDS, orderIdsIn(ftp.files().get(fileName)));
            assertEquals(before, orders());
            assertEquals(ORDER_IDS, List.copyOf(shipments().keySet()));
        }
    }

    /** 같은 XML을 다시 보내고, 그 요청이 step을 이력에 남긴 직후에 끝낸다. */
    private void killAfterResending(String step) throws Exception {
        startProgram();
        long before = countSuccess(step);
        CompletableFuture<HttpResponse<String>> response = sendXml();
        // 이전 시도가 이미 끝났으면 409로 답하고 step을 남기지 않는다.
        waitUntil(step, () -> response.isDone() || countSuccess(step) > before);
        kill();
    }

    private void kill() throws Exception {
        program.destroyForcibly();
        assertTrue(program.waitFor(30, TimeUnit.SECONDS));
        assertConsistent();
    }

    /** 종료 신호를 보낸다. 처리 중인 주문의 STATUS까지 바꾸고 끝난다. */
    private void stop() throws Exception {
        program.toHandle().destroy();
        assertTrue(program.waitFor(60, TimeUnit.SECONDS));
        assertConsistent();
    }

    /** 어느 시점에 끝나도 지켜야 하는 것. */
    private void assertConsistent() throws Exception {
        Map<String, OrderRow> orders = orders();
        Map<String, ShipmentRow> shipments = shipments();
        assertTrue(orders.isEmpty() || orders.size() == VALID_ITEMS, "일부만 저장됨: " + orders.size() + "건");
        shipments.forEach((shipmentId, shipment) -> {
            OrderRow order = orders.get(shipmentId);
            assertTrue(order != null, "주문이 없는 배송: " + shipmentId);
            assertEquals(new ShipmentRow(shipmentId, order.itemId(), order.address()), shipment);
        });
        orders.forEach((orderId, order) -> assertTrue(
                order.status().equals("RECEIVED") || shipments.containsKey(orderId), "배송 없이 SHIPPED: " + orderId));
    }

    private void startProgram() throws Exception {
        program = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dstderr.encoding=UTF-8",
                "-cp", System.getProperty("java.class.path"),
                Main.class.getName())
                .directory(dir.toFile())
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(dir.resolve("output.txt").toFile()))
                .start();
        // 끊긴 연결을 다시 쓰지 않도록 실행할 때마다 새로 만든다.
        http = HttpClient.newHttpClient();
        waitUntil("시작", () -> {
            try (Socket socket = new Socket("127.0.0.1", port)) {
                return true;
            } catch (IOException notYet) {
                return false;
            }
        });
    }

    private CompletableFuture<HttpResponse<String>> sendXml() {
        return http.sendAsync(request("/orders").POST(HttpRequest.BodyPublishers.ofByteArray(XML)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private CompletableFuture<HttpResponse<String>> requestAccountingFile() {
        return http.sendAsync(request("/accounting-files").POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /** 상품 하나가 끝난 자리에서 자른다. 잘린 본문도 형식이 맞아 프로그램이 길이로만 알 수 있다. */
    private void killWhileSendingBody() throws Exception {
        String text = new String(XML, StandardCharsets.ISO_8859_1);
        int cut = text.indexOf("</ITEM>", XML.length / 2) + "</ITEM>".length();
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(30_000);
            socket.getOutputStream().write(("POST /orders HTTP/1.1\r\nHost: localhost\r\n"
                    + "Expect: 100-continue\r\nContent-Length: " + XML.length + "\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            // 서버는 요청을 처리하기 시작할 때 100으로 답한다.
            assertEquals("HTTP/1.1 100",
                    new String(socket.getInputStream().readNBytes(12), StandardCharsets.US_ASCII));
            socket.getOutputStream().write(XML, 0, cut);
            // 연결을 먼저 닫지 않는다. 본문을 기다리는 중에 프로그램이 죽어야 한다.
            Thread.sleep(200);
            kill();
        }
    }

    private long countSuccess(String step) throws Exception {
        return items("SUCCESS").filter(item -> item.get("step").textValue().equals(step)).count();
    }

    /**
     * STATUS를 바꾼 직후에 죽으면 UPDATE_STATUS 이력은 영영 빠지므로 그 건수로는 끝났는지 알 수 없다.
     * SAVE_SHIPMENT는 다시 실행할 때 SKIP으로라도 남는다.
     */
    private long ordersWithShipmentHistory() throws Exception {
        return Stream.concat(items("SUCCESS"), items("SKIP"))
                .filter(item -> item.get("step").textValue().equals("SAVE_SHIPMENT"))
                .map(item -> item.get("orderId").textValue()).distinct().count();
    }

    private Stream<JsonNode> items(String result) throws Exception {
        List<JsonNode> items = new ArrayList<>();
        JSON.readTree(history(result)).get("items").forEach(items::add);
        return items.stream();
    }

    private String history(String result) throws Exception {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));
        HttpResponse<String> response = http.send(
                request("/history?result=" + result + "&date=" + today).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return response.body();
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
    }

    /** 회계 파일명에 들어가는 지원자 이름은 이력에 남기기로 정했다. 여기서는 주문자 정보와 접속 정보를 찾는다. */
    private void assertNoPrivateData(String where, String text) {
        for (String secret : List.of("가상고객", "가상시", "local-secret", config.applicant().key(), "jdbc:")) {
            assertFalse(text.contains(secret), where + "에 남으면 안 되는 값이 있습니다: " + secret);
        }
    }

    private String logs() throws IOException {
        StringBuilder text = new StringBuilder(Files.readString(dir.resolve("output.txt")));
        try (Stream<Path> files = Files.list(dir.resolve("logs"))) {
            for (Path file : files.filter(name -> name.toString().endsWith(".log")).toList()) {
                text.append(Files.readString(file));
            }
        }
        return text.toString();
    }

    private Map<String, OrderRow> orders() throws Exception {
        Map<String, OrderRow> orders = new TreeMap<>();
        try (Connection connection = LocalTables.openOrders(config.orderDb());
             PreparedStatement select = connection.prepareStatement(
                     "SELECT ORDER_ID, ITEM_ID, ADDRESS, STATUS FROM ORDER_TB WHERE APPLICANT_KEY = ?")) {
            select.setString(1, config.applicant().key());
            try (ResultSet rows = select.executeQuery()) {
                while (rows.next()) {
                    orders.put(rows.getString("ORDER_ID"), new OrderRow(
                            rows.getString("ITEM_ID"), rows.getString("ADDRESS"), rows.getString("STATUS")));
                }
            }
        }
        return orders;
    }

    private Map<String, ShipmentRow> shipments() throws Exception {
        Map<String, ShipmentRow> shipments = new TreeMap<>();
        try (Connection connection = LocalTables.openShipments(config.shipmentDb());
             PreparedStatement select = connection.prepareStatement(
                     "SELECT SHIPMENT_ID, ORDER_ID, ITEM_ID, ADDRESS FROM SHIPMENT_TB WHERE APPLICANT_KEY = ?")) {
            select.setString(1, config.applicant().key());
            try (ResultSet rows = select.executeQuery()) {
                while (rows.next()) {
                    shipments.put(rows.getString("SHIPMENT_ID"), new ShipmentRow(
                            rows.getString("ORDER_ID"), rows.getString("ITEM_ID"), rows.getString("ADDRESS")));
                }
            }
        }
        return shipments;
    }

    /** ORDER_ID는 첫 컬럼이고 쉼표나 줄바꿈이 없다. 가짜 샘플의 다른 값에도 줄바꿈이 없다. */
    private static List<String> orderIdsIn(byte[] csv) {
        return new String(csv, StandardCharsets.UTF_8).lines().skip(1).map(line -> line.split(",", 2)[0]).toList();
    }

    private static List<String> texts(JsonNode array) {
        List<String> texts = new ArrayList<>();
        array.forEach(node -> texts.add(node.textValue()));
        return texts;
    }

    private void waitUntil(String what, Callable<Boolean> condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.call()) {
            assertTrue(program.isAlive() && System.nanoTime() < deadline, "기다리던 상태가 되지 않았습니다: " + what);
            Thread.sleep(2);
        }
    }

    /** 저장소의 로컬 설정에서 포트, DB 위치, 배송 주기, 비밀번호만 바꾼다. 비밀번호는 로그에서 찾을 수 있는 값으로 한다. */
    private void writeConfig() throws IOException {
        port = FreePorts.next();
        String text = Files.readString(Path.of("config/local.properties"))
                .replace("server.port=8080", "server.port=" + port)
                .replace("ftp.port=2121", "ftp.port=" + FreePorts.next())
                .replace("shipment.interval.seconds=300", "shipment.interval.seconds=1")
                .replace("password=local", "password=local-secret")
                .replace("jdbc:h2:file:./data", "jdbc:h2:file:" + dir.toAbsolutePath() + "/data");
        Files.createDirectories(dir.resolve("config"));
        Files.writeString(dir.resolve("config/local.properties"), text);
    }
}
