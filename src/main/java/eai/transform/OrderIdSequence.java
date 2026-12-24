package eai.transform;

import java.util.List;
import java.util.Locale;
import java.util.stream.IntStream;

/** 주문 번호 A001~A999, B001~B999, ..., Z999를 차례로 만든다. */
public final class OrderIdSequence {

    private static final int PER_LETTER = 999;
    private static final int LAST = 26 * PER_LETTER;

    private OrderIdSequence() {
    }

    /** lastOrderId 다음부터 count개. 처음이면 null을 넣는다. 남은 번호가 부족하면 빈 목록이다. */
    public static List<String> after(String lastOrderId, int count) {
        int last = lastOrderId == null ? 0 : toNumber(lastOrderId);
        return count > LAST - last ? List.of() : ids(last + 1, last + count);
    }

    /** 두 번호를 포함해 그 사이의 모든 번호. */
    public static List<String> between(String firstOrderId, String lastOrderId) {
        return ids(toNumber(firstOrderId), toNumber(lastOrderId));
    }

    private static List<String> ids(int first, int last) {
        return IntStream.rangeClosed(first, last).mapToObj(OrderIdSequence::toOrderId).toList();
    }

    /** A001은 1, A999는 999, B001은 1000이다. */
    private static int toNumber(String orderId) {
        return (orderId.charAt(0) - 'A') * PER_LETTER + Integer.parseInt(orderId.substring(1));
    }

    private static String toOrderId(int number) {
        char letter = (char) ('A' + (number - 1) / PER_LETTER);
        // 기본 로캘을 쓰면 아랍어처럼 숫자 모양이 다른 환경에서 A001이 아닌 번호가 나온다.
        return String.format(Locale.ROOT, "%c%03d", letter, (number - 1) % PER_LETTER + 1);
    }
}
