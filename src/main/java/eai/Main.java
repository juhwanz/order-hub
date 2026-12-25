package eai;

import eai.adapter.in.HttpApi;
import eai.adapter.out.JdbcOrderStore;
import eai.config.AppConfig;
import eai.config.ConfigException;
import eai.config.LogFiles;
import eai.flow.OrderFlow;
import eai.history.H2HistoryStore;
import eai.history.HistoryException;

import java.io.IOException;
import java.nio.file.Path;
import java.util.TimeZone;
import java.util.logging.Level;
import java.util.logging.Logger;

/** 객체를 만들어 연결하고, 정해진 순서로 시작하고 끝낸다. */
public final class Main {

    private final HttpApi http;
    private final H2HistoryStore history;

    private Main(HttpApi http, H2HistoryStore history) {
        this.http = http;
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
            OrderFlow orders = new OrderFlow(
                    () -> JdbcOrderStore.open(config.orderDb(), config.applicant().key()), history);
            HttpApi http = HttpApi.start(config.server().port(), config.server().threads(), orders);
            log().info("요청을 받습니다. 프로필: " + config.profile() + ", 주소: http://127.0.0.1:" + http.port());
            return new Main(http, history);
        } catch (HistoryException | IOException | RuntimeException e) {
            try (history) {
                throw e;
            }
        }
    }

    /** 처리 중인 작업이 이력을 남길 수 있도록 이력 DB를 마지막에 닫는다. */
    public void stop() {
        log().info("종료를 시작합니다. 받은 요청이 끝나기를 기다립니다.");
        http.close();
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
