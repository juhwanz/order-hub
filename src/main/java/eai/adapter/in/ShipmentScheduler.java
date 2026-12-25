package eai.adapter.in;

import eai.flow.ShipmentFlow;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/** 배송 전달을 주기적으로 실행한다. 스레드가 하나라 실행이 겹치지 않는다. */
public final class ShipmentScheduler {

    private static final Logger LOG = Logger.getLogger(ShipmentScheduler.class.getName());

    private final ScheduledExecutorService thread = Executors.newSingleThreadScheduledExecutor();
    private final ShipmentFlow shipments;

    private ShipmentScheduler(ShipmentFlow shipments) {
        this.shipments = shipments;
    }

    /** 바로 한 번 실행하고, 이후에는 앞 실행이 끝난 때부터 interval만큼 기다렸다가 실행한다. */
    public static ShipmentScheduler start(ShipmentFlow shipments, Duration interval) {
        ShipmentScheduler scheduler = new ShipmentScheduler(shipments);
        scheduler.thread.scheduleWithFixedDelay(scheduler::run, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
        return scheduler;
    }

    private void run() {
        try {
            shipments.deliver();
        } catch (Throwable e) {
            // 예외든 Error든 하나라도 나가면 이후 실행이 알림 없이 모두 취소된다.
            LOG.log(Level.SEVERE, "IF-03 실행이 예상하지 못한 오류로 끝났습니다. 다음 주기에 다시 실행합니다.", e);
        }
    }

    /** 다음 실행과 다음 주문을 막는다. 기다리지 않는다. */
    public void requestStop() {
        shipments.requestStop();
        thread.shutdown();
    }

    /**
     * 처리 중인 주문이 끝나기를 limit까지 기다린다.
     * 이력을 쓰는 스레드를 중단시키면 H2가 파일을 닫아 버리므로 shutdownNow()를 쓰지 않는다.
     */
    public void close(Duration limit) {
        requestStop();
        try {
            if (!thread.awaitTermination(limit.toMillis(), TimeUnit.MILLISECONDS)) {
                LOG.warning("처리 중인 배송 전달이 제한 시간 안에 끝나지 않아 기다리지 않고 종료합니다.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
