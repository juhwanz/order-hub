package eai.flow;

import eai.transform.AssembledOrders.Excluded;

import java.util.List;

/**
 * IF-01의 처리 결과. HTTP 상태 코드는 HttpApi가 정한다.
 * orderIds에는 저장된 주문 번호가 있다. DUPLICATE_REQUEST이면 전에 저장한 번호다.
 * alreadySaved가 true면 이전 시도에서 이미 저장된 것을 확인만 했고 새로 저장하지 않았다.
 * excluded는 SAVED, NO_VALID_ITEM, DUPLICATE_REQUEST에만, previousTxId는 DUPLICATE_REQUEST에만 있다.
 */
public record OrderResult(
        Code code, String txId, List<String> orderIds, boolean alreadySaved,
        List<Excluded> excluded, String previousTxId, String message) {

    public enum Code {
        SAVED, INVALID_XML, NO_VALID_ITEM, DUPLICATE_REQUEST, ORDER_SAVE_FAILED, ORDER_ID_EXHAUSTED,
        RESULT_UNKNOWN, HISTORY_MISMATCH, HISTORY_UNAVAILABLE, INTERNAL_ERROR
    }

    static OrderResult saved(
            String txId, List<String> orderIds, boolean alreadySaved, List<Excluded> excluded) {
        return new OrderResult(Code.SAVED, txId, orderIds, alreadySaved, excluded, null, null);
    }

    static OrderResult duplicate(
            String txId, List<String> orderIds, List<Excluded> excluded, String previousTxId, String message) {
        return new OrderResult(Code.DUPLICATE_REQUEST, txId, orderIds, true, excluded, previousTxId, message);
    }

    static OrderResult failed(Code code, String txId, String message) {
        return new OrderResult(code, txId, List.of(), false, List.of(), null, message);
    }
}
