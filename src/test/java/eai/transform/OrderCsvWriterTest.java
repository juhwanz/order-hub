package eai.transform;

import eai.model.Order;
import eai.model.OrderContent;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class OrderCsvWriterTest {

    private static final String HEADER = "\uFEFFORDER_ID,USER_ID,NAME,ITEM_ID,ITEM_NAME,PRICE,CREATE_TIME\r\n";
    private static final LocalDateTime CREATED = LocalDateTime.of(2026, 1, 2, 3, 4, 5, 678_000_000);

    @Test
    void 정해진_7개_컬럼만_쓰고_주소는_넣지_않는다() {
        String csv = write(order("A001", "홍길동", "티셔츠"), order("A002", "똠방각하", "모자"));

        assertEquals(HEADER
                + "A001,U1,홍길동,I1,티셔츠,20000,2026-01-02 03:04:05\r\n"
                + "A002,U1,똠방각하,I1,모자,20000,2026-01-02 03:04:05\r\n", csv);
        assertFalse(csv.contains("서울"));
    }

    @Test
    void 쉼표와_따옴표와_줄바꿈이_있는_값은_따옴표로_감싼다() {
        String csv = write(order("A001", "홍,길동", "15\" 모니터\n(검정)\r"));

        assertEquals(HEADER + "A001,U1,\"홍,길동\",I1,\"15\"\" 모니터\n(검정)\r\",20000,2026-01-02 03:04:05\r\n", csv);
    }

    @Test
    void DB에_값이_없으면_빈_칸으로_쓴다() {
        Order empty = new Order("A001", new OrderContent(null, null, null, null, null, null), null);

        assertEquals(HEADER + "A001,,,,,,\r\n", write(empty));
    }

    private static Order order(String orderId, String name, String itemName) {
        return new Order(orderId, new OrderContent("U1", "I1", name, "서울", itemName, "20000"), CREATED);
    }

    private static String write(Order... orders) {
        return new String(OrderCsvWriter.write(List.of(orders)), StandardCharsets.UTF_8);
    }
}
