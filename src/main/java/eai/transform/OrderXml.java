package eai.transform;

import java.util.List;
import java.util.Map;

/**
 * 검증하기 전의 주문자와 상품. XML에 나온 순서를 지킨다.
 * 같은 항목이 두 번 나온 것을 검증에서 알 수 있도록 항목마다 값을 모두 담는다.
 */
public record OrderXml(List<Map<String, List<String>>> headers, List<Map<String, List<String>>> items) {

    /** record의 기본 toString은 이름과 주소까지 보여 준다. */
    @Override
    public String toString() {
        return "OrderXml[headers=" + headers.size() + ", items=" + items.size() + "]";
    }
}
