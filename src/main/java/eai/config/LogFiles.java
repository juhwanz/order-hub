package eai.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.FileHandler;
import java.util.logging.LogManager;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

/** java.util.logging의 기본 설정은 콘솔에만 남긴다. 이력 저장이 실패해도 흔적이 남도록 파일에도 남긴다. */
public final class LogFiles {

    private static final int MAX_BYTES = 10 * 1024 * 1024;
    private static final int FILES = 5;

    private LogFiles() {
    }

    /** Java는 종료 신호를 받으면 로그부터 닫는다. 처리 중인 작업을 마무리하며 남기는 로그가 사라지지 않게 막는다. */
    public static final class KeepOpenUntilExit extends LogManager {
        @Override
        public void reset() {
            // 기록마다 파일에 바로 쓰므로 닫지 않고 끝나도 잃는 내용이 없다.
        }
    }

    /**
     * Logger를 처음 쓰기 전에 불러야 한다. 그 뒤에는 LogManager를 바꿀 수 없다.
     * Oracle 드라이버도 로드될 때 Logger를 쓰므로 DB에 접속하기 전이어야 한다.
     */
    public static void start(Path directory) throws IOException {
        System.setProperty("java.util.logging.manager", KeepOpenUntilExit.class.getName());
        if (!(LogManager.getLogManager() instanceof KeepOpenUntilExit)) {
            // 그냥 두면 종료 중 로그만 조용히 사라져 알아채기 어렵다.
            throw new IllegalStateException("LogFiles를 시작하기 전에 로그를 쓴 코드가 있습니다.");
        }
        // 기본 형식은 한 기록을 두 줄로 나눠 찾기 어렵다. 한 줄로 바꾼다.
        System.setProperty("java.util.logging.SimpleFormatter.format", "%1$tF %1$tT.%1$tL %4$s %5$s%6$s%n");

        Files.createDirectories(directory);
        FileHandler file = new FileHandler(directory.resolve("order-hub-%g.log").toString(), MAX_BYTES, FILES, true);
        file.setEncoding("UTF-8");
        file.setFormatter(new SimpleFormatter());
        Logger.getLogger("").addHandler(file);
    }
}
