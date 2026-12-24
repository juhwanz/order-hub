package eai.transform;

import eai.model.OrderContent;
import eai.transform.AssembledOrders.Excluded;
import eai.transform.AssembledOrders.InvalidHeader;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 주문자와 상품을 USER_ID로 연결하고, 맞지 않는 상품만 이유와 함께 제외한다. */
public final class OrderAssembler {

    /** DB의 VARCHAR2(100)이 바이트든 글자든 넘치지 않는 가장 엄격한 기준이다. */
    private static final int MAX_BYTES = 100;

    /** problem이 null이 아니면 이 주문자의 상품을 모두 제외한다. */
    private record Buyer(String name, String address, String problem) {
    }

    private OrderAssembler() {
    }

    public static AssembledOrders assemble(OrderXml xml) {
        List<InvalidHeader> invalidHeaders = new ArrayList<>();
        Map<String, Buyer> buyers = readBuyers(xml.headers(), invalidHeaders);
        List<OrderContent> orders = new ArrayList<>();
        List<Excluded> excluded = new ArrayList<>();
        Set<String> usersWithItem = new HashSet<>();

        for (Map<String, List<String>> item : xml.items()) {
            String userId = singleValue(item, "USER_ID");
            String itemId = singleValue(item, "ITEM_ID");
            Buyer buyer = buyers.get(userId);
            usersWithItem.add(userId);

            String problem = findItemProblem(item, buyer);
            if (problem == null) {
                orders.add(new OrderContent(userId, itemId, buyer.name(), buyer.address(),
                        singleValue(item, "ITEM_NAME"), singleValue(item, "PRICE")));
            } else {
                excluded.add(new Excluded(userId, itemId, problem));
            }
        }

        List<String> usersWithoutItem = new ArrayList<>();
        buyers.forEach((userId, buyer) -> {
            if (buyer.problem() != null) {
                invalidHeaders.add(new InvalidHeader(userId, buyer.problem()));
            } else if (!usersWithItem.contains(userId)) {
                usersWithoutItem.add(userId);
            }
        });
        return new AssembledOrders(orders, excluded, invalidHeaders, usersWithoutItem);
    }

    /** USER_ID를 알 수 없는 주문자 정보는 돌려줄 수 없으므로 invalidHeaders에 바로 담는다. */
    private static Map<String, Buyer> readBuyers(
            List<Map<String, List<String>>> headers, List<InvalidHeader> invalidHeaders) {
        Map<String, Buyer> buyers = new LinkedHashMap<>();
        for (Map<String, List<String>> header : headers) {
            String userId = singleValue(header, "USER_ID");
            String problem = findFieldProblem(header, "USER_ID", "NAME", "ADDRESS");
            if (problem != null) {
                problem = "주문자 정보가 잘못되었습니다. " + problem;
            }
            if (userId == null) {
                invalidHeaders.add(new InvalidHeader(null, problem));
                continue;
            }
            Buyer buyer = new Buyer(singleValue(header, "NAME"), singleValue(header, "ADDRESS"), problem);

            Buyer previous = buyers.putIfAbsent(userId, buyer);
            if (previous != null && !previous.equals(buyer)) {
                buyers.put(userId, new Buyer(null, null, "내용이 다른 주문자 정보가 여러 개 있습니다."));
            }
        }
        return buyers;
    }

    /** 처음 찾은 문제 하나. 없으면 null. */
    private static String findItemProblem(Map<String, List<String>> item, Buyer buyer) {
        String problem = findFieldProblem(item, "USER_ID", "ITEM_ID", "ITEM_NAME", "PRICE");
        if (problem != null) {
            return problem;
        }
        if (!singleValue(item, "PRICE").matches("[0-9]+")) {
            return "PRICE 값이 0 이상의 정수가 아닙니다.";
        }
        return buyer == null ? "주문자 정보가 없습니다." : buyer.problem();
    }

    private static String findFieldProblem(Map<String, List<String>> fields, String... names) {
        for (String name : names) {
            if (fields.getOrDefault(name, List.of()).size() > 1) {
                return name + " 항목이 두 번 이상 나옵니다.";
            }
            String value = singleValue(fields, name);
            if (value == null) {
                return name + " 값이 없습니다.";
            }
            if (value.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
                return name + " 값이 " + MAX_BYTES + "바이트를 넘습니다.";
            }
            // 본문이 EUC-KR이어도 &#233; 같은 표기로 다른 글자가 들어올 수 있다. DB가 표현하지 못하면
            // 다른 글자로 바뀌어 저장되고, 재전송 때 자기 주문을 알아보지 못한다.
            if (!OrderXmlParser.MS949.newEncoder().canEncode(value)) {
                return name + " 값에 EUC-KR로 쓸 수 없는 글자가 있습니다.";
            }
        }
        return null;
    }

    /** 값이 정확히 하나이고 비어 있지 않을 때만 그 값. 아니면 null. */
    private static String singleValue(Map<String, List<String>> fields, String name) {
        List<String> values = fields.getOrDefault(name, List.of());
        return values.size() == 1 && !values.getFirst().isEmpty() ? values.getFirst() : null;
    }
}
