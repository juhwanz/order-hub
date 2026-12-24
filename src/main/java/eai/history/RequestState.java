package eai.history;

/** 같은 본문으로 온 이전 요청들의 상태. txId는 그 상태인 가장 최근 요청이며, NEW이면 null이다. */
public record RequestState(Status status, String txId) {

    public enum Status {
        /** 이전 요청이 없거나 모두 실패했다. 받아도 된다. */
        NEW,
        /** 하나라도 저장에 성공했다. */
        COMPLETED,
        /** 성공한 요청은 없지만, 저장됐는지 알 수 없는 요청이 있다. */
        UNKNOWN
    }
}
