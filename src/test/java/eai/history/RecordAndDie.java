package eai.history;

import eai.history.HistoryEntry.Result;
import eai.history.HistoryEntry.Step;

import java.nio.file.Path;

/** 번호 예약을 남기자마자 프로세스가 죽는 상황을 만든다. */
final class RecordAndDie {

    private RecordAndDie() {
    }

    public static void main(String[] args) throws Exception {
        H2HistoryStore store = H2HistoryStore.open(Path.of(args[0]));
        store.record(HistoryEntry.now("tx-1", Step.RECEIVE, Result.SUCCESS, null, args[1], null));
        store.record(HistoryEntry.now("tx-1", Step.RESERVE_ID, Result.SUCCESS, null, "A001~A002", null));
        // 종료 처리를 하지 않고 바로 끝낸다. kill -9와 같다.
        Runtime.getRuntime().halt(0);
    }
}
