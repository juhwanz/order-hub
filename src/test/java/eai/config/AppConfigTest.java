package eai.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AppConfigTest {

    private static final String[] NO_ARGS = {};
    private static final String[] PROVIDED = {"--profile=provided"};

    private static final String VALID = """
            applicant.key=TEST-KEY
            applicant.name=홍길동
            order.db.url=jdbc:h2:mem:order
            order.db.user=order-user
            order.db.password=order-secret
            shipment.db.url=jdbc:h2:mem:shipment
            shipment.db.user=shipment-user
            shipment.db.password=shipment-secret
            ftp.host=localhost
            ftp.port=2121
            ftp.user=ftp-user
            ftp.password=ftp-secret
            ftp.directory=/upload
            """;

    @TempDir
    Path dir;

    @Test
    void 저장소에_있는_로컬_설정으로_시작할_수_있다() throws Exception {
        AppConfig config = AppConfig.load(NO_ARGS, Path.of(""));

        assertEquals(Profile.LOCAL, config.profile());
        assertFalse(config.orderDb().url().equals(config.shipmentDb().url()),
                "주문 DB와 운송 DB는 나뉘어 있어야 한다");
    }

    @Test
    void 프로필을_지정하지_않으면_로컬_설정을_읽는다() throws Exception {
        writeLocal(VALID);
        writeProvided(VALID.replace("TEST-KEY", "PROVIDED-KEY"));

        assertEquals("TEST-KEY", AppConfig.load(NO_ARGS, dir).applicant().key());
    }

    @Test
    void 제공_환경은_명시했을_때만_읽는다() throws Exception {
        writeLocal(VALID);
        writeProvided(VALID.replace("jdbc:h2:mem:order", "jdbc:oracle:thin:@db.example.com:1521:X"));

        AppConfig config = AppConfig.load(PROVIDED, dir);

        assertEquals(Profile.PROVIDED, config.profile());
        assertEquals("jdbc:oracle:thin:@db.example.com:1521:X", config.orderDb().url());
    }

    @Test
    void 이력_파일은_프로필마다_나뉜다() throws Exception {
        writeLocal(VALID);
        writeProvided(VALID);

        assertEquals(Path.of("data/local/history"), AppConfig.load(NO_ARGS, dir).historyDbPath());
        assertEquals(Path.of("data/provided/history"), AppConfig.load(PROVIDED, dir).historyDbPath());
    }

    @Test
    void 한글_이름이_깨지지_않는다() throws Exception {
        writeLocal(VALID);

        assertEquals("홍길동", AppConfig.load(NO_ARGS, dir).applicant().name());
    }

    @Test
    void 생략한_항목에는_기본값을_쓴다() throws Exception {
        writeLocal(VALID);

        AppConfig config = AppConfig.load(NO_ARGS, dir);

        assertEquals(new AppConfig.Server(8080, 6), config.server());
        assertEquals(Duration.ofMinutes(5), config.shipmentInterval());
        assertEquals(3, config.ftp().attempts());
        assertEquals(new AppConfig.Timeouts(Duration.ofSeconds(10), Duration.ofSeconds(30)), config.timeouts());
    }

    @Test
    void 잘못된_항목을_한_번에_모두_알려_주고_값은_보여_주지_않는다() throws Exception {
        writeLocal(VALID
                .replace("applicant.key=TEST-KEY", "applicant.key=")
                .replace("ftp.port=2121", "ftp.port=wrong-port")
                + "server.port=70000\nshipment.interval.seconds=0\n");

        String message = loadError(NO_ARGS);

        assertTrue(message.contains("applicant.key"), message);
        assertTrue(message.contains("ftp.port"), message);
        assertTrue(message.contains("server.port"), message);
        assertTrue(message.contains("shipment.interval.seconds"), message);
        assertFalse(message.contains("wrong-port"), message);
        assertFalse(message.contains("secret"), message);
    }

    /** 회계 요청과 이력 조회에 하나씩 남겨 두고도 주문을 받을 스레드가 있어야 한다. */
    @Test
    void HTTP_스레드는_3개_이상이어야_한다() throws Exception {
        writeLocal(VALID + "server.threads=2\n");
        assertTrue(loadError(NO_ARGS).contains("server.threads"));

        writeLocal(VALID + "server.threads=3\n");
        assertEquals(3, AppConfig.load(NO_ARGS, dir).server().threads());
    }

    @Test
    void 로컬_프로필은_외부_주소를_거부한다() throws Exception {
        assertLocalRejects("jdbc:h2:mem:order", "jdbc:oracle:thin:@db.example.com:1521:X", "order.db.url");
        assertLocalRejects("jdbc:h2:mem:shipment", "jdbc:h2:tcp://db.example.com/shipment", "shipment.db.url");
        assertLocalRejects("ftp.host=localhost", "ftp.host=ftp.example.com", "ftp.host");
    }

    @Test
    void 모르는_실행_옵션은_거부한다() throws Exception {
        writeLocal(VALID);

        assertTrue(loadError("--profile=prod").contains("--profile="));
        assertTrue(loadError("--porfile=provided").contains("--profile="));
        assertTrue(loadError("--profile=local", "--profile=provided").contains("--profile="));
    }

    @Test
    void 설정_파일이_없으면_파일_이름을_알려_준다() {
        assertTrue(loadError(PROVIDED).contains("provided.properties"));
    }

    @Test
    void 설정을_출력해도_비밀_정보가_보이지_않는다() throws Exception {
        writeLocal(VALID);

        String text = AppConfig.load(NO_ARGS, dir).toString();

        assertFalse(text.contains("secret"), text);
        assertFalse(text.contains("TEST-KEY"), text);
        assertFalse(text.contains("홍길동"), text);
        assertFalse(text.contains("jdbc:"), text);
    }

    private void assertLocalRejects(String from, String to, String expectedKey) throws IOException {
        writeLocal(VALID.replace(from, to));

        String message = loadError(NO_ARGS);

        assertTrue(message.contains(expectedKey), message);
        assertFalse(message.contains("example.com"), message);
    }

    private String loadError(String... args) {
        return assertThrows(ConfigException.class, () -> AppConfig.load(args, dir)).getMessage();
    }

    private void writeLocal(String content) throws IOException {
        write("config/local.properties", content);
    }

    private void writeProvided(String content) throws IOException {
        write("secrets/provided.properties", content);
    }

    private void write(String name, String content) throws IOException {
        Path file = dir.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }
}
