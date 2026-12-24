package eai.setup;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.Console;
import java.io.IOException;
import java.io.PrintStream;
import java.io.Writer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;

/**
 * 접속 API를 호출해 제공 환경의 설정 파일을 만든다. 주문 처리 프로그램과 따로, 사용자가 직접 한 번 실행한다.
 * 실행 방법은 docs/configuration.md에 있다.
 */
public final class FetchSettings {

    private static final Path SETTINGS = Path.of("secrets", "provided.properties");
    private static final Path SAMPLE = Path.of("secrets", "sample-orders.xml");

    private FetchSettings() {
    }

    /** 실행할 때마다 입력받는 값. 코드와 Git에 남기지 않는다. */
    record Input(String url, String name, String phoneNumber, String email, String apiUser, String apiPassword) {
        @Override
        public String toString() {
            return "Input[***]";
        }
    }

    public static void main(String[] args) {
        Console console = System.console();
        if (console == null) {
            System.err.println("비밀번호를 가리고 입력받을 수 있도록 터미널에서 직접 실행하세요.");
            System.exit(1);
        }
        try {
            requireNoFiles(Path.of(""));
            Input input = new Input(
                    console.readLine("접속 API 주소: ").strip(),
                    console.readLine("이름: ").strip(),
                    console.readLine("전화번호 (010-1234-5678 형식): ").strip(),
                    console.readLine("이메일: ").strip(),
                    console.readLine("API username: ").strip(),
                    new String(console.readPassword("API password (화면에 보이지 않음): ")).strip());
            fetch(input, Path.of(""), System.out);
        } catch (SetupException e) {
            System.err.println("설정 파일을 만들지 않았습니다. " + e.getMessage());
            System.exit(1);
        }
    }

    static void fetch(Input input, Path baseDir, PrintStream out) throws SetupException {
        requireNoFiles(baseDir);
        ConnectionResponse response = ConnectionResponse.parse(call(input), input.phoneNumber());
        response.settings().setProperty("applicant.name", input.name());
        save(response, baseDir);
        // 값은 출력하지 않는다.
        out.println("만들었습니다: " + SETTINGS + ", " + SAMPLE);
    }

    private static void requireNoFiles(Path baseDir) throws SetupException {
        for (Path file : new Path[]{SETTINGS, SAMPLE}) {
            if (Files.exists(baseDir.resolve(file))) {
                throw new SetupException("이미 있는 파일은 덮어쓰지 않습니다. 옮긴 뒤 다시 실행하세요: " + file);
            }
        }
    }

    private static byte[] call(Input input) throws SetupException {
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()) {
            byte[] body = new ObjectMapper().writeValueAsBytes(Map.of(
                    "NAME", input.name(),
                    "PHONE_NUMBER", input.phoneNumber(),
                    "E_MAIL", input.email()));
            String account = input.apiUser() + ":" + input.apiPassword();
            HttpRequest request = HttpRequest.newBuilder(apiUri(input.url()))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json; charset=UTF-8")
                    .header("Authorization", "Basic "
                            + Base64.getEncoder().encodeToString(account.getBytes(StandardCharsets.UTF_8)))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build();
            HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() == 401) {
                throw new SetupException("API username 또는 password가 맞지 않습니다.");
            }
            if (response.statusCode() != 200) {
                throw new SetupException("접속 API가 실패했습니다. 응답 코드: " + response.statusCode());
            }
            return response.body();
        } catch (IOException e) {
            throw new SetupException("접속 API를 호출할 수 없습니다. 주소와 네트워크를 확인하세요.", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SetupException("호출이 중단되었습니다.", e);
        }
    }

    private static URI apiUri(String url) throws SetupException {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new SetupException("접속 API 주소의 형식이 잘못되었습니다.", e);
        }
        // 개인정보와 비밀번호를 암호화하지 않고 보내는 실수를 막는다. 이 컴퓨터로 보내는 테스트만 예외다.
        if (!"https".equals(uri.getScheme()) && !"127.0.0.1".equals(uri.getHost())) {
            throw new SetupException("접속 API 주소는 https로 시작해야 합니다.");
        }
        return uri;
    }

    private static void save(ConnectionResponse response, Path baseDir) throws SetupException {
        try {
            Files.createDirectories(baseDir.resolve(SETTINGS).getParent());
            // CREATE_NEW는 그 사이에 파일이 생겼어도 덮어쓰지 않는다.
            Files.write(baseDir.resolve(SAMPLE), response.sampleXml(), StandardOpenOption.CREATE_NEW);
            try (Writer writer = Files.newBufferedWriter(
                    baseDir.resolve(SETTINGS), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW)) {
                // 직접 이어 붙이지 않고 store를 쓴다. 비밀번호의 역슬래시 같은 특수 문자를 알맞게 바꿔 준다.
                response.settings().store(writer, null);
            }
        } catch (IOException e) {
            throw new SetupException("파일을 저장하다가 실패했습니다. secrets 폴더에 남은 파일을 확인하세요.", e);
        }
    }
}
