package eai.config;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;

/** 프로필에 맞는 설정 파일을 읽고 검증한 결과. 항목 설명은 docs/configuration.md에 있다. */
public record AppConfig(
        Profile profile,
        Server server,
        Applicant applicant,
        Duration shipmentInterval,
        Database orderDb,
        Database shipmentDb,
        Ftp ftp,
        Path historyDbPath,
        Timeouts timeouts) {

    public record Server(int port, int threads) {
    }

    public record Applicant(String key, String name) {
        /** record의 기본 toString은 모든 값을 보여 주므로 로그에 남지 않게 가린다. */
        @Override
        public String toString() {
            return "Applicant[***]";
        }
    }

    public record Database(String url, String user, String password) {
        @Override
        public String toString() {
            return "Database[***]";
        }
    }

    public record Ftp(String host, int port, String user, String password, String directory, int attempts) {
        @Override
        public String toString() {
            return "Ftp[***]";
        }
    }

    public record Timeouts(Duration connect, Duration response) {
    }

    public static AppConfig load(String[] args, Path baseDir) throws ConfigException {
        Profile profile = Profile.fromArgs(args);
        SettingsReader settings = new SettingsReader(readFile(baseDir, profile));

        AppConfig config = new AppConfig(
                profile,
                new Server(
                        settings.port("server.port", 8080),
                        settings.intAtLeast(3, "server.threads", 6)),
                new Applicant(
                        settings.required("applicant.key"),
                        settings.required("applicant.name")),
                settings.seconds("shipment.interval.seconds", 300),
                database(settings, "order.db"),
                database(settings, "shipment.db"),
                new Ftp(
                        settings.required("ftp.host"),
                        settings.requiredPort("ftp.port"),
                        settings.required("ftp.user"),
                        settings.required("ftp.password"),
                        settings.required("ftp.directory"),
                        settings.positiveInt("ftp.attempts", 3)),
                Path.of(settings.optional("history.db.path", "data/" + profile + "/history")),
                new Timeouts(
                        settings.seconds("timeout.connect.seconds", 10),
                        settings.seconds("timeout.response.seconds", 30)));
        settings.throwIfInvalid();

        if (profile == Profile.LOCAL) {
            config.requireLocalTargets();
        }
        return config;
    }

    private static Database database(SettingsReader settings, String prefix) {
        return new Database(
                settings.required(prefix + ".url"),
                settings.required(prefix + ".user"),
                settings.required(prefix + ".password"));
    }

    private static Properties readFile(Path baseDir, Profile profile) throws ConfigException {
        Path file = baseDir.resolve(profile.file());
        if (!Files.isRegularFile(file)) {
            throw new ConfigException("설정 파일이 없습니다: " + profile.file());
        }
        Properties properties = new Properties();
        // Properties.load(InputStream)은 ISO-8859-1로 읽어 한글이 깨진다.
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IOException | IllegalArgumentException e) {
            throw new ConfigException("설정 파일을 읽을 수 없습니다. UTF-8 형식인지 확인하세요: " + profile.file());
        }
        return properties;
    }

    /** 제공 환경은 데이터를 지울 수 없다. 로컬 설정에 실수로 적힌 외부 주소로 접속하는 것을 막는다. */
    private void requireLocalTargets() throws ConfigException {
        requireLocalDatabase("order.db.url", orderDb.url());
        requireLocalDatabase("shipment.db.url", shipmentDb.url());
        if (!ftp.host().equals("localhost") && !ftp.host().equals("127.0.0.1")) {
            throw new ConfigException("local 프로필에서는 이 컴퓨터의 FTP만 쓸 수 있습니다: ftp.host");
        }
    }

    private static void requireLocalDatabase(String key, String url) throws ConfigException {
        // H2도 tcp나 ssl 주소를 쓰면 다른 컴퓨터에 접속할 수 있다.
        boolean local = url.startsWith("jdbc:h2:file:") || url.startsWith("jdbc:h2:mem:");
        if (!local) {
            throw new ConfigException("local 프로필에서는 H2 파일 DB나 메모리 DB만 쓸 수 있습니다: " + key);
        }
    }
}
