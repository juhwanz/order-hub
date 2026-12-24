package eai.setup;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import eai.config.AppConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 진짜 접속 API를 부르지 않는다. 이 컴퓨터에 띄운 가짜 API와 만든 값만 쓴다. */
class FetchSettingsTest {

    private static final String PHONE = "010-1234-5678";
    private static final String TRICKY_PASSWORD = "p\\w=1#2!:가";
    private static final byte[] SAMPLE = "<HEADER><NAME>홍길동</NAME></HEADER>".getBytes(Charset.forName("EUC-KR"));

    @TempDir
    Path dir;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private HttpServer api;
    private String responseBody;
    private String receivedBody;
    private int calls;

    @BeforeEach
    void startApi() throws Exception {
        responseBody = response("PASSWORD");
        api = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        api.createContext("/", this::answer);
        api.start();
    }

    @AfterEach
    void stopApi() {
        api.stop(0);
    }

    /** 기대값은 openssl로 만들었다. 같은 코드로 암호화하고 풀면 둘 다 틀려도 통과하기 때문이다. */
    @Test
    void 다른_프로그램이_암호화한_값을_푼다() throws Exception {
        assertEquals("가짜 비밀번호\\1",
                new ConnectionCipher(PHONE).decrypt("z8fpjrNB3iYZ4YXDr9RBw9dLPtvva/G+Ey6FKc976ag="));
    }

    @Test
    void 만든_설정_파일을_주문_프로그램이_그대로_읽는다() throws Exception {
        fetch(input(PHONE, "api-password"));

        AppConfig config = AppConfig.load(new String[]{"--profile=provided"}, dir);
        assertEquals(new AppConfig.Applicant("TEST-KEY", "홍길동"), config.applicant());
        assertEquals(new AppConfig.Database("jdbc:oracle:thin:@db.example.com:1521:X", "order-user", TRICKY_PASSWORD),
                config.orderDb());
        assertEquals(new AppConfig.Database("jdbc:oracle:thin:@db2.example.com:1521:X", "ship-user", TRICKY_PASSWORD),
                config.shipmentDb());
        assertEquals(new AppConfig.Ftp("ftp.example.com", 21, "ftp-user", TRICKY_PASSWORD, "/upload", 3), config.ftp());
        assertTrue(receivedBody.contains("\"NAME\":\"홍길동\""), "한글 이름이 깨지지 않고 전달되어야 한다");
    }

    @Test
    void 샘플_XML은_받은_바이트_그대로_저장한다() throws Exception {
        fetch(input(PHONE, "api-password"));

        assertArrayEquals(SAMPLE, Files.readAllBytes(dir.resolve("secrets/sample-orders.xml")));
    }

    @Test
    void 전화번호가_다르면_파일을_만들지_않는다() {
        assertFails("전화번호", input("010-0000-0000", "api-password"));
    }

    @Test
    void API_계정이_틀리면_파일을_만들지_않는다() {
        assertFails("username", input(PHONE, "wrong-password"));
    }

    @Test
    void 응답에_항목이_없으면_이름을_알려_주고_파일을_만들지_않는다() throws Exception {
        responseBody = response("PW");
        assertFails("PASSWORD", input(PHONE, "api-password"));

        responseBody = "<html>TEST-KEY</html>";
        assertFails("JSON", input(PHONE, "api-password"));
    }

    @Test
    void 이미_파일이_있으면_바꾸지_않고_API도_부르지_않는다() throws Exception {
        for (String name : new String[]{"provided.properties", "sample-orders.xml"}) {
            Path file = dir.resolve("secrets").resolve(name);
            Files.createDirectories(file.getParent());
            Files.writeString(file, "기존 내용");

            SetupException error = assertThrows(SetupException.class, () -> fetch(input(PHONE, "api-password")));

            assertTrue(error.getMessage().contains(name), error.getMessage());
            assertEquals("기존 내용", Files.readString(file));
            Files.delete(file);
        }
        assertEquals(0, calls);
    }

    @Test
    void 암호화하지_않는_주소로는_보내지_않는다() {
        FetchSettings.Input plain = new FetchSettings.Input(
                "http://api.example.com/", "홍길동", PHONE, "test@example.com", "api-user", "api-password");

        assertFails("https", plain);
    }

    @Test
    void 화면에_비밀_정보를_출력하지_않는다() throws Exception {
        FetchSettings.Input input = input(PHONE, "api-password");
        fetch(input);

        String shown = out.toString(StandardCharsets.UTF_8) + input
                + ConnectionResponse.parse(responseBody.getBytes(StandardCharsets.UTF_8), PHONE);
        for (String secret : new String[]{"TEST-KEY", TRICKY_PASSWORD, "example.com", "api-password", PHONE, "홍길동"}) {
            assertFalse(shown.contains(secret), shown);
        }
    }

    private void assertFails(String expected, FetchSettings.Input input) {
        SetupException error = assertThrows(SetupException.class, () -> fetch(input));
        assertTrue(error.getMessage().contains(expected), error.getMessage());
        assertFalse(error.getMessage().contains("TEST-KEY"), error.getMessage());
        assertFalse(Files.exists(dir.resolve("secrets")), "실패하면 아무 파일도 남기지 않아야 한다");
    }

    private void fetch(FetchSettings.Input input) throws SetupException {
        FetchSettings.fetch(input, dir, new PrintStream(out, true, StandardCharsets.UTF_8));
    }

    private FetchSettings.Input input(String phone, String apiPassword) {
        String url = "http://127.0.0.1:" + api.getAddress().getPort() + "/";
        return new FetchSettings.Input(url, "홍길동", phone, "test@example.com", "api-user", apiPassword);
    }

    private void answer(HttpExchange exchange) throws IOException {
        calls++;
        receivedBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String expected = "Basic " + Base64.getEncoder()
                .encodeToString("api-user:api-password".getBytes(StandardCharsets.UTF_8));
        boolean allowed = expected.equals(exchange.getRequestHeaders().getFirst("Authorization"));
        byte[] body = responseBody.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(allowed ? 200 : 401, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private static String response(String passwordField) throws Exception {
        return """
                {"APPLICANT_KEY": "TEST-KEY",
                 "ORDER_TB_CONN": {"URL": "%s", "ID": "%s", "%s": "%s", "TABLE": "%s"},
                 "SHIPMENT_TB_CONN": {"URL": "%s", "ID": "%s", "PASSWORD": "%s", "TABLE": "%s"},
                 "FTP_CONN": {"URL": "%s", "PORT": "%s", "ID": "%s", "PASSWORD": "%s", "PATH": "%s"},
                 "SAMPLE_DATA": "%s"}
                """.formatted(
                encrypt("jdbc:oracle:thin:@db.example.com:1521:X"), encrypt("order-user"),
                passwordField, encrypt(TRICKY_PASSWORD), encrypt("ORDER_TB"),
                encrypt("jdbc:oracle:thin:@db2.example.com:1521:X"), encrypt("ship-user"),
                encrypt(TRICKY_PASSWORD), encrypt("SHIPMENT_TB"),
                encrypt("ftp.example.com"), encrypt("21"), encrypt("ftp-user"),
                encrypt(TRICKY_PASSWORD), encrypt("/upload"),
                Base64.getEncoder().encodeToString(SAMPLE));
    }

    private static String encrypt(String value) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-1").digest(PHONE.getBytes(StandardCharsets.UTF_8));
        Cipher cipher = Cipher.getInstance("AES/ECB/PKCS5Padding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(Arrays.copyOf(hash, 16), "AES"));
        return Base64.getEncoder().encodeToString(cipher.doFinal(value.getBytes(StandardCharsets.UTF_8)));
    }
}
