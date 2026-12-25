package eai.flow;

/**
 * IF-02의 처리 결과. HTTP 상태 코드는 HttpApi가 정한다.
 * fileName은 SENT에만 있다. FTP_RESULT_UNKNOWN이면 사람이 확인할 파일명을 message에 넣는다.
 */
public record AccountingResult(Code code, String txId, String fileName, int orderCount, String message) {

    public enum Code {
        SENT, NO_ORDER, ACCOUNTING_IN_PROGRESS, ORDER_READ_FAILED,
        FTP_UPLOAD_FAILED, FTP_RESULT_UNKNOWN, INTERNAL_ERROR
    }

    static AccountingResult sent(String txId, String fileName, int orderCount) {
        return new AccountingResult(Code.SENT, txId, fileName, orderCount, null);
    }

    static AccountingResult noOrder(String txId) {
        return new AccountingResult(Code.NO_ORDER, txId, null, 0, null);
    }

    static AccountingResult failed(Code code, String txId, String message) {
        return new AccountingResult(code, txId, null, 0, message);
    }
}
