package eai.history;

/** 본문 하나가 예약한 주문 번호 범위. 이력에는 A001~A063처럼 적는다. txId는 예약을 남긴 요청이다. */
public record Reservation(String firstOrderId, String lastOrderId, boolean finished, String txId) {

    private static final String SEPARATOR = "~";

    public static String range(String firstOrderId, String lastOrderId) {
        return firstOrderId + SEPARATOR + lastOrderId;
    }

    public String range() {
        return range(firstOrderId, lastOrderId);
    }

    static Reservation of(String range, boolean finished, String txId) {
        return new Reservation(range.substring(0, range.indexOf(SEPARATOR)), lastOrderIdOf(range), finished, txId);
    }

    static String lastOrderIdOf(String range) {
        return range.substring(range.indexOf(SEPARATOR) + 1);
    }
}
