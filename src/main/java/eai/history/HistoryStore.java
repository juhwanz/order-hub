package eai.history;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/** 단계별 처리 결과를 남기고 찾는다. */
public interface HistoryStore {

    /** 디스크에 쓰기를 마친 뒤에 돌아온다. 그래서 바로 멈춰도 기록이 남는다. */
    void record(HistoryEntry entry) throws HistoryException;

    /** 여러 줄을 전부 남기거나 전부 남기지 않는다. 디스크에는 한 번만 쓴다. */
    void recordAll(List<HistoryEntry> entries) throws HistoryException;

    /** 같은 본문 해시의 마지막 번호 예약. 없으면 빈 값. */
    Optional<Reservation> findLastReservation(String bodyHash) throws HistoryException;

    /** 모든 요청을 통틀어 가장 큰 예약 번호. 없으면 빈 값. */
    Optional<String> findLastReservedOrderId() throws HistoryException;

    /** 기록한 순서로 돌려준다. */
    List<HistoryEntry> findByOrderId(String orderId) throws HistoryException;

    /** 날짜는 한국 시간 기준이다. 기록한 순서로 돌려준다. */
    List<HistoryEntry> findByResult(HistoryEntry.Result result, LocalDate date) throws HistoryException;
}
