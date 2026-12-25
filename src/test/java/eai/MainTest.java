package eai;

import eai.config.AppConfig;
import eai.config.ConfigException;
import eai.history.H2HistoryStore;
import eai.history.HistoryEntry;
import eai.history.HistoryEntry.Result;
import eai.history.HistoryEntry.Step;
import eai.local.LocalFtpServer;
import eai.local.LocalTables;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MainTest {

    private static final String[] NO_ARGS = {};

    @TempDir
    Path dir;

    @Test
    void 로컬_설정으로_시작하면_요청을_받고_끝내면_받지_않는다() throws Exception {
        int port = writeLocalConfig();

        Main app = Main.start(NO_ARGS, dir);
        try {
            assertTrue(Files.exists(dir.resolve("data/local/history.mv.db")));
            assertEquals(405, get(port));
        } finally {
            app.stop();
        }
        assertThrows(IOException.class, () -> get(port));
    }

    @Test
    void 시작할_때_결과_없이_멈춘_요청을_UNKNOWN으로_남긴다() throws Exception {
        writeLocalConfig();
        try (H2HistoryStore history = openHistory()) {
            history.record(HistoryEntry.now("tx-1", Step.RESERVE_ID, Result.SUCCESS, null, "A001~A002", null));
        }

        Main.start(NO_ARGS, dir).stop();

        try (H2HistoryStore history = openHistory()) {
            assertEquals(List.of("tx-1"), today(history, Result.UNKNOWN).stream().map(HistoryEntry::txId).toList());
        }
    }

    @Test
    void 시작하면_남아_있던_주문의_배송을_바로_전달한다() throws Exception {
        writeLocalConfig();
        AppConfig config = AppConfig.load(NO_ARGS, dir);
        LocalTables.openShipments(config.shipmentDb()).close();
        try (Connection orders = LocalTables.openOrders(config.orderDb());
             PreparedStatement insert = orders.prepareStatement("INSERT INTO ORDER_TB"
                     + " (ORDER_ID, APPLICANT_KEY, ITEM_ID, ADDRESS, STATUS) VALUES ('A001', ?, 'I1', '서울', 'RECEIVED')")) {
            insert.setString(1, config.applicant().key());
            insert.executeUpdate();

            Main app = Main.start(NO_ARGS, dir);
            try (PreparedStatement shipped = orders.prepareStatement(
                    "SELECT COUNT(*) FROM ORDER_TB WHERE STATUS = 'SHIPPED'")) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                while (count(shipped) == 0) {
                    assertTrue(System.nanoTime() < deadline, "배송이 전달되지 않았습니다.");
                    Thread.sleep(20);
                }
            } finally {
                app.stop();
            }
        }
        // 상태를 바꾼 직후에 종료했어도 그 이력까지 남아야 한다.
        try (H2HistoryStore history = openHistory()) {
            assertEquals(List.of(Step.SAVE_SHIPMENT, Step.UPDATE_STATUS),
                    history.findByOrderId("A001").stream().map(HistoryEntry::step).toList());
        }
    }

    /** HTTP 요청을 기다리는 동안 배송이 계속되면, 기다린 만큼 다음 주문으로 넘어간다. */
    @Test
    void 종료하면_HTTP_요청을_기다리는_동안에도_다음_주문을_전달하지_않는다() throws Exception {
        int port = writeLocalConfig();
        AppConfig config = AppConfig.load(NO_ARGS, dir);
        LocalTables.openShipments(config.shipmentDb()).close();
        try (Connection orders = LocalTables.openOrders(config.orderDb());
             PreparedStatement insert = orders.prepareStatement("INSERT INTO ORDER_TB"
                     + " (ORDER_ID, APPLICANT_KEY, ITEM_ID, ADDRESS, STATUS) VALUES (?, ?, 'I1', '서울', 'RECEIVED')");
             PreparedStatement shipped = orders.prepareStatement(
                     "SELECT COUNT(*) FROM ORDER_TB WHERE STATUS = 'SHIPPED'")) {
            for (int i = 1; i <= 999; i++) {
                insert.setString(1, "A%03d".formatted(i));
                insert.setString(2, config.applicant().key());
                insert.addBatch();
            }
            insert.executeBatch();

            Main app = Main.start(NO_ARGS, dir);
            CompletableFuture<Void> stopping;
            try (Socket socket = new Socket("127.0.0.1", port)) {
                socket.setSoTimeout(30_000);
                socket.getOutputStream().write(("POST /orders HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                        + "Expect: 100-continue\r\nContent-Length: 1\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                assertEquals("HTTP/1.1 100",
                        new String(socket.getInputStream().readNBytes(12), StandardCharsets.US_ASCII));

                stopping = CompletableFuture.runAsync(app::stop);
                Thread.sleep(300);
                int afterStop = count(shipped);
                Thread.sleep(500);

                assertFalse(stopping.isDone());
                assertEquals(afterStop, count(shipped));
                assertTrue(afterStop < 999, afterStop + "건");
            }
            stopping.get(30, TimeUnit.SECONDS);
        }
    }

    @Test
    void 회계_파일을_요청하면_설정한_FTP에_내_이름으로_올린다() throws Exception {
        int port = writeLocalConfig();
        AppConfig config = AppConfig.load(NO_ARGS, dir);
        LocalTables.openShipments(config.shipmentDb()).close();
        try (Connection orders = LocalTables.openOrders(config.orderDb());
             LocalFtpServer ftp = LocalFtpServer.start(config.ftp())) {
            insertOrder(orders, config.applicant().key());

            Main app = Main.start(NO_ARGS, dir);
            try {
                assertEquals(201, requestAccountingFile(port));
            } finally {
                app.stop();
            }

            assertEquals(1, ftp.files().size());
            assertTrue(ftp.files().keySet().iterator().next().startsWith("주문목록_홍길동_"), ftp.files().toString());
        }
    }

    /** FTP가 꺼져 있으면 1초마다 다시 올린다. 첫 실패 뒤에 종료하면 남은 시도를 하지 않아야 한다. */
    @Test
    void 종료하면_회계_파일의_다음_업로드_시도로_넘어가지_않는다() throws Exception {
        int port = writeLocalConfig();
        AppConfig config = AppConfig.load(NO_ARGS, dir);
        LocalTables.openShipments(config.shipmentDb()).close();
        try (Connection orders = LocalTables.openOrders(config.orderDb())) {
            insertOrder(orders, config.applicant().key());

            Main app = Main.start(NO_ARGS, dir);
            CompletableFuture<Integer> response = CompletableFuture.supplyAsync(() -> requestAccountingFile(port));
            // 같은 프로세스에서는 실행 중인 프로그램의 이력 DB를 함께 열 수 있다.
            try (H2HistoryStore history = openHistory()) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                while (uploadFailures(history).isEmpty()) {
                    assertTrue(System.nanoTime() < deadline, "업로드를 시도하지 않았습니다.");
                    Thread.sleep(20);
                }
                app.stop();

                assertEquals(502, response.get(30, TimeUnit.SECONDS));
                // 실제로 시도한 기록에만 파일명이 있다.
                assertEquals(1, uploadFailures(history).stream().filter(entry -> entry.refValue() != null).count());
            }
        }
    }

    @Test
    void 설정이_잘못되면_시작하지_않는다() {
        ConfigException e = assertThrows(ConfigException.class, () -> Main.start(NO_ARGS, dir));
        assertTrue(e.getMessage().contains("local.properties"), e.getMessage());
    }

    @Test
    void 포트를_이미_쓰고_있으면_포트를_알리고_시작하지_않는다() throws Exception {
        int port = writeLocalConfig();
        try (ServerSocket used = new ServerSocket(port, 0, InetAddress.getByName("127.0.0.1"))) {
            IOException e = assertThrows(IOException.class, () -> Main.start(NO_ARGS, dir));
            assertTrue(e.getMessage().contains(String.valueOf(used.getLocalPort())), e.getMessage());
        }
    }

    @Test
    void 같은_이력_파일을_쓰는_두_번째_프로그램은_시작하지_않고_로그를_남긴다() throws Exception {
        writeLocalConfig();
        try (H2HistoryStore first = openHistory()) {
            // 잠금은 프로세스 단위라 실제로 프로그램을 하나 더 띄워야 확인할 수 있다.
            Process second = startProgram();
            assertTrue(second.waitFor(30, TimeUnit.SECONDS));

            assertEquals(1, second.exitValue());
            assertTrue(output().contains("이미 실행 중인지"), output());
            assertTrue(log().contains("HistoryException"), log());
        }
    }

    /** 본문을 절반만 보낸 상태에서 종료 신호를 보내면, 신호를 받을 때 확실히 처리 중인 요청이 된다. */
    @Test
    void 처리_중에_종료_신호를_받으면_저장과_이력과_응답까지_마치고_끝난다() throws Exception {
        int port = writeLocalConfig();
        AppConfig.Database orderDb = AppConfig.load(NO_ARGS, dir).orderDb();
        LocalTables.openOrders(orderDb).close();
        byte[] body = ("<HEADER><USER_ID>U1</USER_ID><NAME>홍길동</NAME><ADDRESS>서울</ADDRESS></HEADER>"
                + "<ITEM><USER_ID>U1</USER_ID><ITEM_ID>I1</ITEM_ID><ITEM_NAME>모자</ITEM_NAME><PRICE>1</PRICE></ITEM>")
                .getBytes(Charset.forName("MS949"));

        Process program = startProgram();
        try {
            waitForLog(program, "요청을 받습니다");
            try (Socket socket = new Socket("127.0.0.1", port)) {
                socket.setSoTimeout(30_000);
                // 서버는 요청을 처리하기 시작할 때 100으로 답한다.
                socket.getOutputStream().write(("POST /orders HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                        + "Expect: 100-continue\r\nContent-Length: " + body.length + "\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                InputStream in = socket.getInputStream();
                assertEquals("HTTP/1.1 100", new String(in.readNBytes(12), StandardCharsets.US_ASCII));
                socket.getOutputStream().write(body, 0, body.length / 2);

                program.toHandle().destroy();
                waitForLog(program, "종료를 시작합니다");
                // H2나 로그가 스스로 닫힌다면 그럴 시간을 준다.
                Thread.sleep(500);
                socket.getOutputStream().write(body, body.length / 2, body.length - body.length / 2);

                String response = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(response.contains("HTTP/1.1 201"), response);
            }
            assertTrue(program.waitFor(30, TimeUnit.SECONDS));
        } finally {
            program.destroyForcibly();
        }

        assertTrue(log().contains("종료했습니다"), log());
        assertFalse(log().contains("홍길동") || log().contains("서울"), log());
        try (H2HistoryStore history = openHistory()) {
            // 주문 한 건과 요청 전체
            assertEquals(2, today(history, Result.SUCCESS).stream()
                    .filter(entry -> entry.step() == Step.SAVE_ORDER).count());
        }
        try (Connection connection = LocalTables.openOrders(orderDb);
             PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM ORDER_TB");
             ResultSet rows = statement.executeQuery()) {
            rows.next();
            assertEquals(1, rows.getInt(1));
        }
    }

    /** 실제 로컬 설정에서 포트와 DB 위치만 바꾼다. 실행 중인 로컬 프로그램이나 그 데이터와 섞이지 않게 한다. */
    private int writeLocalConfig() throws IOException {
        int port;
        int ftpPort;
        try (ServerSocket free = new ServerSocket(0); ServerSocket freeForFtp = new ServerSocket(0)) {
            port = free.getLocalPort();
            ftpPort = freeForFtp.getLocalPort();
        }
        String config = Files.readString(Path.of("config/local.properties"))
                .replace("server.port=8080", "server.port=" + port)
                .replace("ftp.port=2121", "ftp.port=" + ftpPort)
                .replace("jdbc:h2:file:./data", "jdbc:h2:file:" + dir.toAbsolutePath() + "/data");
        Files.createDirectories(dir.resolve("config"));
        Files.writeString(dir.resolve("config/local.properties"), config);
        return port;
    }

    private Process startProgram() throws IOException {
        return new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dstderr.encoding=UTF-8",
                "-cp", System.getProperty("java.class.path"),
                Main.class.getName())
                .directory(dir.toFile())
                .redirectErrorStream(true).redirectOutput(dir.resolve("output.txt").toFile())
                .start();
    }

    private void waitForLog(Process program, String text) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!Files.exists(dir.resolve("logs/order-hub-0.log")) || !log().contains(text)) {
            assertTrue(program.isAlive() && System.nanoTime() < deadline, "로그가 남지 않았습니다: " + text + "\n" + output());
            Thread.sleep(50);
        }
    }

    private String output() throws IOException {
        return Files.readString(dir.resolve("output.txt"));
    }

    private String log() throws IOException {
        return Files.readString(dir.resolve("logs/order-hub-0.log"));
    }

    private H2HistoryStore openHistory() throws Exception {
        return H2HistoryStore.open(dir.resolve("data/local/history"));
    }

    private static List<HistoryEntry> today(H2HistoryStore history, Result result) throws Exception {
        return history.findByResult(result, LocalDate.now(ZoneId.of("Asia/Seoul")));
    }

    private static List<HistoryEntry> uploadFailures(H2HistoryStore history) throws Exception {
        return today(history, Result.FAIL).stream().filter(entry -> entry.step() == Step.UPLOAD_FTP).toList();
    }

    private static void insertOrder(Connection orders, String applicantKey) throws SQLException {
        try (PreparedStatement insert = orders.prepareStatement("INSERT INTO ORDER_TB"
                + " (ORDER_ID, APPLICANT_KEY, ITEM_ID, ADDRESS, STATUS) VALUES ('A001', ?, 'I1', '서울', 'RECEIVED')")) {
            insert.setString(1, applicantKey);
            insert.executeUpdate();
        }
    }

    private static int requestAccountingFile(int port) {
        try {
            HttpURLConnection connection = (HttpURLConnection)
                    URI.create("http://127.0.0.1:" + port + "/accounting-files").toURL().openConnection();
            connection.setRequestMethod("POST");
            try {
                return connection.getResponseCode();
            } finally {
                connection.disconnect();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static int count(PreparedStatement statement) throws SQLException {
        try (ResultSet rows = statement.executeQuery()) {
            rows.next();
            return rows.getInt(1);
        }
    }

    private static int get(int port) throws IOException {
        HttpURLConnection connection =
                (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/orders").toURL().openConnection();
        try {
            return connection.getResponseCode();
        } finally {
            connection.disconnect();
        }
    }
}
