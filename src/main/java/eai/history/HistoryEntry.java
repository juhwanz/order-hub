package eai.history;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

/**
 * 이력 한 줄. 이름, 주소, 비밀번호는 넣지 않는다. 회계 파일명에 든 지원자 이름만 예외다.
 * orderId는 요청 전체에 대한 기록이면 null이다. refValue와 message도 없으면 null이다.
 */
public record HistoryEntry(
        String txId,
        Step step,
        Result result,
        String orderId,
        String refValue,
        String message,
        LocalDateTime createdAt) {

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    public enum Result {
        SUCCESS, FAIL, SKIP, UNKNOWN
    }

    /** 단계마다 속한 인터페이스가 하나뿐이라 함께 적어 둔다. 서로 어긋난 기록을 만들 수 없다. */
    public enum Step {
        RECEIVE("IF-01"),
        VALIDATE("IF-01"),
        RESERVE_ID("IF-01"),
        SAVE_ORDER("IF-01"),
        CREATE_FILE("IF-02"),
        UPLOAD_FTP("IF-02"),
        SAVE_SHIPMENT("IF-03"),
        UPDATE_STATUS("IF-03");

        private final String ifId;

        Step(String ifId) {
            this.ifId = ifId;
        }

        public String ifId() {
            return ifId;
        }
    }

    /** 지금 시각으로 만든다. DB가 마이크로초까지만 저장하므로 저장 전후의 값이 같게 맞춘다. */
    public static HistoryEntry now(
            String txId, Step step, Result result, String orderId, String refValue, String message) {
        LocalDateTime createdAt = LocalDateTime.now(SEOUL).truncatedTo(ChronoUnit.MICROS);
        return new HistoryEntry(txId, step, result, orderId, refValue, message, createdAt);
    }
}
