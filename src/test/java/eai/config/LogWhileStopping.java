package eai.config;

import java.nio.file.Path;
import java.util.logging.Logger;

/** 종료 신호를 받은 뒤에도 하던 일을 마무리하며 로그를 남기는 프로그램. */
final class LogWhileStopping {

    private LogWhileStopping() {
    }

    public static void main(String[] args) throws Exception {
        LogFiles.start(Path.of(args[0]));
        Logger log = Logger.getLogger("test");
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                // Java가 로그를 먼저 닫을 시간을 준다.
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            log.info("마무리 로그");
        }));
    }
}
