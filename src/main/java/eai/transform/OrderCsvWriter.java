package eai.transform;

import eai.model.Order;
import eai.model.OrderContent;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** 주문 목록을 회계 파일로 바꾼다. 회계에 필요 없는 주소와 STATUS는 넣지 않는다. */
public final class OrderCsvWriter {

    // BOM이 없으면 엑셀이 UTF-8로 읽지 않아 한글이 깨진다.
    private static final String BOM = "\uFEFF";
    private static final String HEADER = "ORDER_ID,USER_ID,NAME,ITEM_ID,ITEM_NAME,PRICE,CREATE_TIME";
    private static final String LINE_END = "\r\n";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private OrderCsvWriter() {
    }

    public static byte[] write(List<Order> orders) {
        StringBuilder csv = new StringBuilder(BOM).append(HEADER).append(LINE_END);
        for (Order order : orders) {
            csv.append(line(order)).append(LINE_END);
        }
        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String line(Order order) {
        OrderContent content = order.content();
        return Stream.of(order.orderId(), content.userId(), content.name(), content.itemId(),
                        content.itemName(), content.price(), format(order.createTime()))
                .map(OrderCsvWriter::escape)
                .collect(Collectors.joining(","));
    }

    private static String format(LocalDateTime time) {
        return time == null ? null : TIME.format(time);
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        boolean needsQuotes = value.contains(",") || value.contains("\"")
                || value.contains("\n") || value.contains("\r");
        return needsQuotes ? "\"" + value.replace("\"", "\"\"") + "\"" : value;
    }
}
