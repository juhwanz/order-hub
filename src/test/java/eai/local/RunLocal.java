package eai.local;

import eai.Main;
import eai.config.AppConfig;
import eai.config.LogFiles;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.concurrent.CountDownLatch;

/** ./gradlew runLocal의 시작점. 제공 환경을 대신할 DB, FTP, 샘플을 준비하고 프로그램을 실행한다. */
public final class RunLocal {

    private static final Path SAMPLE = Path.of("data", "local", "sample-orders.xml");

    private RunLocal() {
    }

    public static void main(String[] args) throws Exception {
        // DB에 처음 접속할 때 Oracle 드라이버가 로그를 초기화한다. 그 뒤에는 종료 중 로그를 지키는 설정을 넣을 수 없다.
        System.setProperty("java.util.logging.manager", LogFiles.KeepOpenUntilExit.class.getName());

        // 실행 옵션을 받지 않으므로 항상 local 프로필이다. 외부 주소는 AppConfig가 거부한다.
        String[] local = {};
        AppConfig config = AppConfig.load(local, Path.of(""));

        // 메모리 DB는 애플리케이션의 연결이 모두 닫힌 사이에도 살아 있어야 한다.
        try (Connection orders = LocalTables.openOrders(config.orderDb());
             Connection shipments = LocalTables.openShipments(config.shipmentDb());
             LocalFtpServer ftp = LocalFtpServer.start(config.ftp())) {
            Files.createDirectories(SAMPLE.getParent());
            Files.write(SAMPLE, SampleOrders.eucKr());
            System.out.println("로컬 DB와 샘플을 준비했습니다: " + SAMPLE);
            System.out.println("테스트용 FTP: 127.0.0.1:" + ftp.port() + " (끝내려면 Ctrl+C)");

            Main app = Main.launch(local);
            waitForShutdown(app);
        }
    }

    /** 종료 신호를 받으면 프로그램을 먼저 끝낸다. 처리 중인 요청이 쓰는 DB와 FTP는 그다음에 닫는다. */
    private static void waitForShutdown(Main app) throws InterruptedException {
        CountDownLatch stopped = new CountDownLatch(1);
        Thread launcher = Thread.currentThread();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            app.stop();
            stopped.countDown();
            try {
                launcher.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "run-local-shutdown"));
        stopped.await();
    }
}
