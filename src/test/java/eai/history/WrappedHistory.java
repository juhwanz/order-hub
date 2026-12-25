package eai.history;

import eai.history.HistoryEntry.Result;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/** 진짜 이력 저장소에 그대로 넘긴다. 테스트에서 필요한 메서드만 바꿔 오류를 끼워 넣는다. */
public class WrappedHistory implements HistoryStore {
    private final HistoryStore history;

    public WrappedHistory(HistoryStore history) {
        this.history = history;
    }

    @Override
    public void record(HistoryEntry entry) throws HistoryException {
        recordAll(List.of(entry));
    }

    @Override
    public void recordAll(List<HistoryEntry> entries) throws HistoryException {
        history.recordAll(entries);
    }

    @Override
    public Optional<Reservation> findLastReservation(String bodyHash) throws HistoryException {
        return history.findLastReservation(bodyHash);
    }

    @Override
    public Optional<String> findLastReservedOrderId() throws HistoryException {
        return history.findLastReservedOrderId();
    }

    @Override
    public List<HistoryEntry> findByOrderId(String orderId) throws HistoryException {
        return history.findByOrderId(orderId);
    }

    @Override
    public List<HistoryEntry> findByResult(Result result, LocalDate date) throws HistoryException {
        return history.findByResult(result, date);
    }
}
