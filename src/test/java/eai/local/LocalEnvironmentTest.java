package eai.local;

import eai.config.AppConfig;
import org.apache.commons.net.ftp.FTP;
import org.apache.commons.net.ftp.FTPClient;
import org.apache.commons.net.ftp.FTPFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.net.BindException;
import java.net.ConnectException;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 로컬 환경이 제공 환경을 충분히 흉내 내는지 확인한다. docs/testing.md의 "로컬 환경 확인"과 짝을 이룬다. */
class LocalEnvironmentTest {

    private static final String PK_DUPLICATE = "23505";
    private static final String CHECK_VIOLATION = "23513";
    private static final String VALUE_TOO_LONG = "22001";

    @TempDir
    Path dir;

    @Test
    void 생성_일시를_빼고_저장하면_DB가_오늘_날짜로_채운다() throws Exception {
        try (Connection orders = openOrders(); Connection shipments = openShipments()) {
            insertOrder(orders, "A001", "KEY-1");
            insertShipment(shipments, "A001", "KEY-1");

            assertEquals(1, count(orders, "ORDER_TB WHERE APPLICANT_KEY = 'KEY-1' AND CREATE_TIME >= TRUNC(SYSDATE)"));
            assertEquals(1, count(shipments, "SHIPMENT_TB WHERE APPLICANT_KEY = 'KEY-1' AND CREATE_DATE >= TRUNC(SYSDATE)"));
        }
    }

    @Test
    void 번호와_지원자_키가_모두_같을_때만_PK_중복이다() throws Exception {
        try (Connection orders = openOrders(); Connection shipments = openShipments()) {
            insertOrder(orders, "A001", "KEY-1");
            insertOrder(orders, "A001", "KEY-2");
            insertShipment(shipments, "A001", "KEY-1");
            insertShipment(shipments, "A001", "KEY-2");

            assertSqlState(PK_DUPLICATE, () -> insertOrder(orders, "A001", "KEY-1"));
            assertSqlState(PK_DUPLICATE, () -> insertShipment(shipments, "A001", "KEY-1"));
        }
    }

    @Test
    void ID_형식_오류는_PK_중복과_다른_코드로_구분된다() throws Exception {
        try (Connection orders = openOrders(); Connection shipments = openShipments()) {
            for (String wrongId : new String[]{"a001", "A01", "A0001", "1001"}) {
                assertSqlState(CHECK_VIOLATION, () -> insertOrder(orders, wrongId, "KEY-1"));
                assertSqlState(CHECK_VIOLATION, () -> insertShipment(shipments, wrongId, "KEY-1"));
            }
        }
    }

    @Test
    void 길이_제한은_바이트가_아니라_글자로_센다() throws Exception {
        try (Connection orders = openOrders()) {
            // 300바이트도 저장된다. 그래서 100바이트 제한은 프로그램이 직접 검사해야 한다.
            insertOrder(orders, "A001", "가".repeat(100));

            assertSqlState(VALUE_TOO_LONG, () -> insertOrder(orders, "A002", "가".repeat(101)));
        }
    }

    @Test
    void 메모리_DB를_초기화한_뒤_새_연결에서도_테이블을_쓸_수_있다() throws Exception {
        AppConfig.Database orders = new AppConfig.Database("jdbc:h2:mem:local-orders;MODE=Oracle;DB_CLOSE_DELAY=0", "tester", "test-password");
        AppConfig.Database shipments = new AppConfig.Database("jdbc:h2:mem:local-shipments;MODE=Oracle;DB_CLOSE_DELAY=0", "tester", "test-password");
        try (Connection keptOrderDb = LocalTables.openOrders(orders);
             Connection keptShipmentDb = LocalTables.openShipments(shipments)) {
            try (Connection orderDb = DriverManager.getConnection(orders.url(), orders.user(), orders.password());
                 Connection shipmentDb = DriverManager.getConnection(shipments.url(), shipments.user(), shipments.password())) {
                insertOrder(orderDb, "A001", "KEY-1");
                insertShipment(shipmentDb, "A001", "KEY-1");
            }
            try (Connection orderDb = DriverManager.getConnection(orders.url(), orders.user(), orders.password());
                 Connection shipmentDb = DriverManager.getConnection(shipments.url(), shipments.user(), shipments.password())) {
                assertEquals(1, count(orderDb, "ORDER_TB WHERE APPLICANT_KEY = 'KEY-1'"));
                assertEquals(1, count(shipmentDb, "SHIPMENT_TB WHERE APPLICANT_KEY = 'KEY-1'"));
            }
        }
    }

    @Test
    void DB_연결을_열어_두면_다른_프로세스가_같은_파일을_열_수_없다() throws Exception {
        String url = "jdbc:h2:file:" + dir.resolve("history").toAbsolutePath();

        try (Connection kept = DriverManager.getConnection(url)) {
            assertEquals(OpenDatabase.LOCKED, openInOtherProcess(url));
        }
        // 닫은 뒤에는 열려야, 위 실패가 잠금 때문이라고 말할 수 있다.
        assertEquals(0, openInOtherProcess(url));
    }

    @Test
    void FTP_목록에서_한글_파일명과_크기를_확인할_수_있다() throws Exception {
        byte[] content = "주문".getBytes(StandardCharsets.UTF_8);
        String first = "주문목록_홍길동_20260101_090000000.csv";
        String second = "주문목록_홍길동_20260101_090000001.csv";

        try (LocalFtpServer server = LocalFtpServer.start(ftp(0))) {
            FTPClient client = new FTPClient();
            client.setControlEncoding("UTF-8");
            client.connect("127.0.0.1", server.port());
            try {
                assertTrue(client.login("tester", "test-password"));
                client.enterLocalPassiveMode();
                assertTrue(client.setFileType(FTP.BINARY_FILE_TYPE));
                assertTrue(client.changeWorkingDirectory("/upload"));
                assertTrue(client.storeFile(first, new ByteArrayInputStream(content)));
                assertTrue(client.storeFile(second, new ByteArrayInputStream(content)));

                FTPFile[] files = client.listFiles();

                assertEquals(2, files.length);
                Set<String> names = new HashSet<>();
                for (FTPFile file : files) {
                    names.add(file.getName());
                    assertEquals(content.length, file.getSize());
                }
                assertEquals(Set.of(first, second), names);
            } finally {
                client.disconnect();
            }
        }
    }

    @Test
    void FTP_포트를_이미_쓰고_있으면_바로_실패한다() throws Exception {
        try (LocalFtpServer server = LocalFtpServer.start(ftp(0))) {
            assertThrows(BindException.class, () -> LocalFtpServer.start(ftp(server.port())));
        }
    }

    @Test
    void FTP_기존_파일은_덮어쓰거나_다운로드하거나_이름을_바꾸거나_삭제할_수_없다() throws Exception {
        String name = "orders.csv";
        byte[] original = {1, 2, 3};
        try (LocalFtpServer server = LocalFtpServer.start(ftp(0))) {
            FTPClient client = new FTPClient();
            client.setConnectTimeout(3000);
            client.setDefaultTimeout(3000);
            client.connect("127.0.0.1", server.port());
            try {
                assertTrue(client.login("tester", "test-password"));
                client.enterLocalPassiveMode();
                assertTrue(client.setFileType(FTP.BINARY_FILE_TYPE));
                assertTrue(client.changeWorkingDirectory("/upload"));
                assertTrue(client.storeFile(name, new ByteArrayInputStream(original)));

                assertFalse(client.storeFile(name, new ByteArrayInputStream(new byte[]{4})));
                assertEquals(502, client.sendCommand("RETR", name));
                assertEquals(502, client.sendCommand("RNFR", name));
                assertEquals(502, client.sendCommand("RNTO", "renamed.csv"));
                assertFalse(client.deleteFile(name));

                FTPFile[] files = client.listFiles();
                assertEquals(1, files.length);
                assertEquals(name, files[0].getName());
                assertEquals(original.length, files[0].getSize());
            } finally {
                client.disconnect();
            }
        }
    }

    @Test
    void FTP_수동_모드_데이터_포트는_루프백에만_바인딩된다() throws Exception {
        var otherAddress = NetworkInterface.networkInterfaces()
                .flatMap(NetworkInterface::inetAddresses)
                .filter(address -> address instanceof Inet4Address && !address.isLoopbackAddress())
                .findFirst();
        assumeTrue(otherAddress.isPresent(), "루프백 이외의 IPv4 주소가 필요합니다.");

        try (LocalFtpServer server = LocalFtpServer.start(ftp(0))) {
            FTPClient client = new FTPClient();
            client.setConnectTimeout(3000);
            client.setDefaultTimeout(3000);
            client.connect("127.0.0.1", server.port());
            try {
                assertTrue(client.login("tester", "test-password"));
                assertEquals(229, client.sendCommand("EPSV"));
                String reply = client.getReplyString();
                int port = Integer.parseInt(reply.substring(reply.indexOf("(|||") + 4, reply.indexOf("|)")));

                try (Socket probe = new Socket()) {
                    assertThrows(ConnectException.class,
                            () -> probe.connect(new InetSocketAddress(otherAddress.orElseThrow(), port), 3000));
                }
            } finally {
                client.disconnect();
            }
        }
    }

    @Test
    void 가짜_샘플은_실제_샘플과_건수와_순서의_특징이_같다() throws Exception {
        // newDecoder는 잘못된 바이트가 있으면 예외를 던진다.
        String xml = Charset.forName("EUC-KR").newDecoder()
                .decode(ByteBuffer.wrap(SampleOrders.eucKr())).toString();
        assertTrue(xml.startsWith("<HEADER>"), "XML 선언과 최상위 태그가 없어야 한다");

        Element root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(new InputSource(new StringReader("<ROOT>" + xml + "</ROOT>"))).getDocumentElement();
        NodeList headers = root.getElementsByTagName("HEADER");
        NodeList items = root.getElementsByTagName("ITEM");
        Set<String> users = new HashSet<>();
        for (int i = 0; i < headers.getLength(); i++) {
            users.add(userId(headers.item(i)));
        }
        Set<String> buyers = new HashSet<>();
        int linked = 0;
        for (int i = 0; i < items.getLength(); i++) {
            if (users.contains(userId(items.item(i)))) {
                linked++;
                buyers.add(userId(items.item(i)));
            }
        }

        assertEquals(15, users.size());
        assertEquals(70, items.getLength());
        assertEquals(63, linked);
        assertEquals(4, users.size() - buyers.size());
        assertNotEquals(userId(headers.item(0)), userId(items.item(0)), "첫 주문자 뒤에 다른 주문자의 상품이 온다");
    }

    private static String userId(Node node) {
        return ((Element) node).getElementsByTagName("USER_ID").item(0).getTextContent();
    }

    private Connection openOrders() throws SQLException {
        return LocalTables.openOrders(database("order"));
    }

    private Connection openShipments() throws SQLException {
        return LocalTables.openShipments(database("shipment"));
    }

    private AppConfig.Database database(String name) {
        String url = "jdbc:h2:file:" + dir.resolve(name).toAbsolutePath() + ";MODE=Oracle";
        return new AppConfig.Database(url, "tester", "test-password");
    }

    private static AppConfig.Ftp ftp(int port) {
        return new AppConfig.Ftp("127.0.0.1", port, "tester", "test-password", "/upload", 3);
    }

    private static void insertOrder(Connection connection, String id, String key) throws SQLException {
        insert(connection, "INSERT INTO ORDER_TB (ORDER_ID, APPLICANT_KEY) VALUES (?, ?)", id, key);
    }

    private static void insertShipment(Connection connection, String id, String key) throws SQLException {
        insert(connection, "INSERT INTO SHIPMENT_TB (SHIPMENT_ID, APPLICANT_KEY) VALUES (?, ?)", id, key);
    }

    private static void insert(Connection connection, String sql, String id, String key) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, id);
            statement.setString(2, key);
            statement.executeUpdate();
        }
    }

    private static int count(Connection connection, String from) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM " + from);
             ResultSet result = statement.executeQuery()) {
            result.next();
            return result.getInt(1);
        }
    }

    private static void assertSqlState(String expected, Executable action) {
        assertEquals(expected, assertThrows(SQLException.class, action).getSQLState());
    }

    private static int openInOtherProcess(String url) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"),
                OpenDatabase.class.getName(), url)
                .inheritIO()
                .start();
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("다른 프로세스가 끝나지 않았습니다.");
        }
        return process.exitValue();
    }
}
