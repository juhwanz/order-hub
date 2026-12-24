package eai.transform;

import eai.model.OrderContent;

import java.util.List;

/**
 * 저장할 주문과 제외한 상품. 둘 다 XML에 나온 순서다.
 * 잘못된 주문자 정보는 상품이 없어도 invalidHeaders에 담는다. usersWithoutItem에는 정상인 주문자만 있다.
 */
public record AssembledOrders(
        List<OrderContent> orders,
        List<Excluded> excluded,
        List<InvalidHeader> invalidHeaders,
        List<String> usersWithoutItem) {

    /** ID를 하나로 정할 수 없으면(없거나, 비었거나, 두 번 나옴) null이다. */
    public record Excluded(String userId, String itemId, String reason) {
    }

    /** userId는 Excluded와 같은 경우에 null이다. */
    public record InvalidHeader(String userId, String reason) {
    }
}
