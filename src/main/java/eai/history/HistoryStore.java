package eai.history;

import java.time.LocalDate;
import java.util.List;

/** 단계별 처리 결과를 남기고 찾는다. */
public interface HistoryStore {

    /** 디스크에 쓰기를 마친 뒤에 돌아온다. 그래서 바로 멈춰도 기록이 남는다. */
    void record(HistoryEntry entry) throws HistoryException;

    /** 같은 본문 해시의 모든 이전 요청을 보고 판단한다. */
    RequestState findRequestState(String bodyHash) throws HistoryException;

    /** 기록한 순서로 돌려준다. */
    List<HistoryEntry> findByOrderId(String orderId) throws HistoryException;

    /** 날짜는 한국 시간 기준이다. 기록한 순서로 돌려준다. */
    List<HistoryEntry> findByResult(HistoryEntry.Result result, LocalDate date) throws HistoryException;
}
