package eai;

import eai.config.AppConfig;
import eai.config.ConfigException;
import eai.config.LogFiles;
import eai.history.H2HistoryStore;
import eai.history.HistoryException;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.TimeZone;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class Main {

    private Main() {
    }

    public static void main(String[] args) {
        // 로그 시각도 실행하는 컴퓨터 설정과 관계없이 한국 시간으로 남긴다.
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Seoul"));
        try {
            LogFiles.start(Path.of("logs"));
        } catch (IOException e) {
            System.err.println("시작할 수 없습니다. 로그 파일을 만들 수 없습니다: logs");
            System.exit(1);
        }
        int exitCode = run(args, Path.of(""), System.out, System.err);
        if (exitCode != 0) {
            System.exit(exitCode);
        }
    }

    /** 종료 코드를 돌려준다. System.exit를 직접 부르지 않아야 테스트할 수 있다. */
    static int run(String[] args, Path baseDir, PrintStream out, PrintStream err) {
        AppConfig config;
        H2HistoryStore history;
        try {
            config = AppConfig.load(args, baseDir);
            history = H2HistoryStore.open(baseDir.resolve(config.historyDbPath()));
        } catch (ConfigException e) {
            err.println("시작할 수 없습니다. " + e.getMessage());
            return 1;
        } catch (HistoryException e) {
            log(e);
            err.println("시작할 수 없습니다. " + e.getMessage());
            return 1;
        }

        try (history) {
            int interrupted = history.recordInterruptedReservations();
            if (interrupted > 0) {
                Logger.getLogger(Main.class.getName()).warning(
                        "지난 실행에서 저장 결과를 남기지 못한 주문 요청이 " + interrupted + "건 있습니다. 이력에서 UNKNOWN을 확인하세요.");
            }
            out.println("설정을 읽고 이력 DB를 준비했습니다. 프로필: " + config.profile());
            return 0;
        } catch (HistoryException e) {
            log(e);
            err.println("정상적으로 끝내지 못했습니다. " + e.getMessage());
            return 1;
        }
    }

    /** Logger를 static 필드로 두면 LogFiles.start보다 먼저 만들어져 종료 중 로그 설정이 적용되지 않는다. */
    private static void log(HistoryException e) {
        Logger.getLogger(Main.class.getName()).log(Level.SEVERE, "이력 DB 오류", e);
    }
}
