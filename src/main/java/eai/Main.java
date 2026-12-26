package eai;

import eai.adapter.in.HttpApi;
import eai.adapter.in.ShipmentScheduler;
import eai.adapter.out.FtpAccountingFileSender;
import eai.adapter.out.JdbcOrderStore;
import eai.adapter.out.JdbcShipmentStore;
import eai.config.AppConfig;
import eai.config.ConfigException;
import eai.config.LogFiles;
import eai.flow.AccountingFlow;
import eai.flow.OrderFlow;
import eai.flow.OrderStore;
import eai.flow.ShipmentFlow;
import eai.flow.StoreFactory;
import eai.history.H2HistoryStore;
import eai.history.HistoryException;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.TimeZone;
import java.util.logging.Level;
import java.util.logging.Logger;

/** 객체를 만들어 연결하고, 정해진 순서로 시작하고 끝낸다. */
public final class Main {

    /** HTTP 요청과 배송 전달이 함께 쓰는 시간이다. */
    private static final Duration SHUTDOWN_LIMIT = Duration.ofSeconds(60);

    private final HttpApi http;
    private final AccountingFlow accounting;
    private final ShipmentScheduler shipments;
    private final H2HistoryStore history;

    private Main(HttpApi http, AccountingFlow accounting, ShipmentScheduler shipments, H2HistoryStore history) {
        this.http = http;
        this.accounting = accounting;
        this.shipments = shipments;
        this.history = history;
    }

    public static void main(String[] args) {
        try {
            Main app = launch(args);
            Runtime.getRuntime().addShutdownHook(new Thread(app::stop, "order-hub-shutdown"));
        } catch (ConfigException e) {
            exit(e);
        } catch (HistoryException | IOException e) {
            log().log(Level.SEVERE, "시작할 수 없습니다.", e);
            exit(e);
        }
    }

    private static void exit(Exception e) {
        System.err.println("시작할 수 없습니다. " + e.getMessage());
        System.exit(1);
    }

    /** 로그까지 준비하고 시작한다. 끝낼 때 stop()을 부르는 것은 부른 쪽이 맡는다. */
    public static Main launch(String[] args) throws ConfigException, HistoryException, IOException {
        // 로그 시각도 실행하는 컴퓨터 설정과 관계없이 한국 시간으로 남긴다.
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Seoul"));
        try {
            LogFiles.start(Path.of("logs"));
        } catch (IOException e) {
            throw new IOException("로그 파일을 만들 수 없습니다: logs", e);
        }
        return start(args, Path.of(""));
    }

    static Main start(String[] args, Path baseDir) throws ConfigException, HistoryException, IOException {
        AppConfig config = AppConfig.load(args, baseDir);
        H2HistoryStore history = H2HistoryStore.open(baseDir.resolve(config.historyDbPath()));
        try {
            // 처리 중인 요청을 멈춘 것으로 보지 않도록 HTTP 서버보다 먼저 한다.
            int interrupted = history.recordInterruptedReservations();
            if (interrupted > 0) {
                log().warning("지난 실행에서 저장 결과를 남기지 못한 주문 요청이 " + interrupted
                        + "건 있습니다. 이력에서 UNKNOWN을 확인하세요.");
            }
            int uploads = history.recordInterruptedUploads();
            if (uploads > 0) {
                log().warning("지난 실행에서 올린 결과를 남기지 못한 회계 파일이 " + uploads
                        + "건 있습니다. 이력에서 UNKNOWN을 확인하세요.");
            }
            String applicantKey = config.applicant().key();
            StoreFactory<OrderStore> orderStores =
                    () -> JdbcOrderStore.open(config.orderDb(), config.timeouts(), applicantKey);
            AccountingFlow accounting = new AccountingFlow(orderStores,
                    new FtpAccountingFileSender(config.ftp(), config.timeouts()), history,
                    config.applicant().name(), config.ftp().attempts());
            HttpApi http = HttpApi.start(config.server().port(), config.server().threads(),
                    new OrderFlow(orderStores, history), accounting, history);
            log().info("요청을 받습니다. 프로필: " + config.profile() + ", 주소: http://127.0.0.1:" + http.port());
            // 마지막에 시작한다. 뒤에서 시작이 실패하면 배송을 전달하던 스레드가 닫힌 이력 DB를 쓰게 된다.
            ShipmentScheduler shipments = ShipmentScheduler.start(new ShipmentFlow(orderStores,
                    () -> JdbcShipmentStore.open(config.shipmentDb(), config.timeouts(), applicantKey), history),
                    config.shipmentInterval());
            return new Main(http, accounting, shipments, history);
        } catch (HistoryException | IOException | RuntimeException e) {
            try (history) {
                throw e;
            }
        }
    }

    /** 처리 중인 작업이 이력을 남길 수 있도록 이력 DB를 마지막에 닫는다. */
    public void stop() {
        log().info("종료를 시작합니다. 받은 요청과 배송 전달이 끝나기를 기다립니다.");
        long startedAt = System.nanoTime();
        // 기다리는 동안 배송은 다음 주문으로, 회계 전달은 다음 업로드 시도로 넘어가지 않게 먼저 알린다.
        shipments.requestStop();
        accounting.requestStop();
        http.close(SHUTDOWN_LIMIT);
        shipments.close(SHUTDOWN_LIMIT.minusNanos(System.nanoTime() - startedAt));
        try {
            history.close();
            log().info("종료했습니다.");
        } catch (HistoryException e) {
            log().log(Level.SEVERE, "이력 DB를 닫지 못했습니다.", e);
        }
    }

    /** Logger를 static 필드로 두면 LogFiles.start보다 먼저 만들어져 종료 중 로그 설정이 적용되지 않는다. */
    private static Logger log() {
        return Logger.getLogger(Main.class.getName());
    }
}
