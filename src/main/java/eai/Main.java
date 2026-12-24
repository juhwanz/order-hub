package eai;

import eai.config.AppConfig;
import eai.config.ConfigException;

import java.io.PrintStream;
import java.nio.file.Path;

public final class Main {

    private Main() {
    }

    public static void main(String[] args) {
        int exitCode = run(args, Path.of(""), System.out, System.err);
        if (exitCode != 0) {
            System.exit(exitCode);
        }
    }

    /** 종료 코드를 돌려준다. System.exit를 직접 부르지 않아야 테스트할 수 있다. */
    static int run(String[] args, Path baseDir, PrintStream out, PrintStream err) {
        try {
            AppConfig config = AppConfig.load(args, baseDir);
            out.println("설정을 읽었습니다. 프로필: " + config.profile());
            return 0;
        } catch (ConfigException e) {
            err.println("시작할 수 없습니다. " + e.getMessage());
            return 1;
        }
    }
}
