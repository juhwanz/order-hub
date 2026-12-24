package eai.transform;

import eai.local.SampleOrders;
import org.junit.jupiter.api.Test;
import org.xml.sax.InputSource;
import org.xml.sax.SAXParseException;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrderXmlParserTest {

    private static final Charset MS949 = Charset.forName("MS949");

    @Test
    void 샘플에서_주문자와_상품을_모두_읽는다() throws Exception {
        OrderXml xml = OrderXmlParser.parse(SampleOrders.eucKr());

        assertEquals(15, xml.headers().size());
        assertEquals(70, xml.items().size());
        assertEquals(List.of("가상고객01"), xml.headers().getFirst().get("NAME"));
    }

    @Test
    void EUC_KR에_없는_확장_한글도_깨지지_않는다() throws Exception {
        assertEquals(List.of("똠방각하"), parse("<HEADER><NAME>똠방각하</NAME></HEADER>").headers().getFirst().get("NAME"));
    }

    @Test
    void 값의_앞뒤_공백과_줄바꿈을_없앤다() throws Exception {
        // 마지막 공백은 한글 입력기로 넣는 전각 공백이다.
        OrderXml xml = parse("<ITEM><ITEM_NAME>\n  긴팔 티셔츠 \u3000</ITEM_NAME></ITEM>");

        assertEquals(List.of("긴팔 티셔츠"), xml.items().getFirst().get("ITEM_NAME"));
    }

    @Test
    void 두_번_나온_항목은_둘_다_남겨_검증에서_알_수_있게_한다() throws Exception {
        OrderXml xml = parse("<ITEM><PRICE>1</PRICE><PRICE>2</PRICE></ITEM>");

        assertEquals(List.of("1", "2"), xml.items().getFirst().get("PRICE"));
    }

    @Test
    void 특수문자와_CDATA와_주석이_있어도_값을_그대로_읽는다() throws Exception {
        OrderXml xml = parse("<!-- 주석 --><ITEM><ITEM_NAME>A&amp;B<!-- 주석 --><![CDATA[<C>]]></ITEM_NAME></ITEM>");

        assertEquals(List.of("A&B<C>"), xml.items().getFirst().get("ITEM_NAME"));
    }

    @Test
    void 주문자와_상품_안의_모르는_항목은_무시한다() throws Exception {
        OrderXml xml = parse("<ITEM><PRICE>1</PRICE><MEMO><A>x</A></MEMO></ITEM>");

        assertEquals(List.of("1"), xml.items().getFirst().get("PRICE"));
        assertFalse(xml.items().getFirst().containsKey("MEMO"));
    }

    @Test
    void 인코딩이_맞지_않으면_거부한다() {
        // 태그는 정상이고 값 한 바이트만 MS949에 없다. 다른 이유로 거부되면 이 테스트에 의미가 없다.
        assertInvalid("<ITEM><ITEM_NAME>\u00FF</ITEM_NAME></ITEM>".getBytes(StandardCharsets.ISO_8859_1));
    }

    @Test
    void MS949로도_읽히는_UTF8_본문을_거부한다() throws Exception {
        String even = "<HEADER><NAME>쳤듬밑쩔쭐림</NAME></HEADER>";
        // 엄격하게 읽어도 오류가 나지 않는 값이어야 이 테스트에 의미가 있다.
        MS949.newDecoder().decode(ByteBuffer.wrap(even.getBytes(StandardCharsets.UTF_8)));

        assertInvalid(even.getBytes(StandardCharsets.UTF_8));
        assertInvalid("<HEADER><NAME>홍길동</NAME></HEADER>".getBytes(StandardCharsets.UTF_8));
        assertEquals(List.of("쳤듬밑쩔쭐림"), parse(even).headers().getFirst().get("NAME"));
    }

    @Test
    void 깨진_XML을_거부한다() {
        assertInvalid("<ITEM><PRICE>1</PRICE>");
        assertInvalid("<ITEM><PRICE>1</ITEM></PRICE>");
        assertInvalid("<ITEM><ITEM_NAME>A&B</ITEM_NAME></ITEM>");
        assertInvalid("<ITEM></ITEM></ORDERS><ORDERS>");
    }

    @Test
    void DOCTYPE을_거부한다() {
        assertInvalid("<!DOCTYPE A [<!ENTITY e SYSTEM \"file:///etc/hosts\">]><ITEM><ITEM_NAME>&e;</ITEM_NAME></ITEM>");
        // 위는 감싸는 태그 때문에도 실패하므로, 감싸지 않은 문서로 파서 설정을 따로 확인한다.
        assertThrows(SAXParseException.class, () -> OrderXmlParser.newDocumentBuilder()
                .parse(new InputSource(new StringReader("<!DOCTYPE A [<!ENTITY e \"x\">]><A>&e;</A>"))));
    }

    @Test
    void 파서가_본문_일부를_콘솔에_출력하지_않는다() {
        PrintStream original = System.err;
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        System.setErr(new PrintStream(err, true));
        try {
            assertInvalid("<HEADER><ADDRESS>A&비밀주소 1</ADDRESS></HEADER>");
        } finally {
            System.setErr(original);
        }
        assertEquals("", err.toString());
    }

    @Test
    void 정해진_자리가_아닌_곳의_태그와_글자를_거부한다() {
        assertInvalid("<ORDER></ORDER>");
        assertInvalid("<ITEM></ITEM>홍길동");
        assertInvalid("<ITEM></ITEM><![CDATA[홍길동]]>");
        assertInvalid("<ITEM>홍길동<PRICE>1</PRICE></ITEM>");
        assertInvalid("<ITEM><ITEM_NAME>티<B>셔</B>츠</ITEM_NAME></ITEM>");
        // 무시하면 안쪽 상품이 흔적 없이 빠진다.
        assertInvalid("<ITEM><PRICE>1</PRICE><ITEM><PRICE>2</PRICE></ITEM></ITEM>");
        assertInvalid("<ITEM><PRICE>1</PRICE><MEMO><A><ITEM><PRICE>2</PRICE></ITEM></A></MEMO></ITEM>");
        assertInvalid("<ITEM><PRICE>1</PRICE><MEMO><HEADER></HEADER></MEMO></ITEM>");
    }

    @Test
    void 오류에_줄_번호는_있고_본문_내용은_없다() {
        InvalidXmlException e = assertInvalid("<HEADER>\n<ADDRESS>A&비밀주소 1</ADDRESS></HEADER>");

        assertTrue(e.getMessage().contains("2번째 줄"), e.getMessage());
        assertFalse(e.getMessage().contains("비밀주소"), e.getMessage());
        // 파서의 원래 메시지에는 본문 일부가 들어갈 수 있다.
        assertNull(e.getCause());
    }

    private static OrderXml parse(String xml) throws InvalidXmlException {
        return OrderXmlParser.parse(xml.getBytes(MS949));
    }

    private static InvalidXmlException assertInvalid(String xml) {
        return assertInvalid(xml.getBytes(MS949));
    }

    private static InvalidXmlException assertInvalid(byte[] body) {
        return assertThrows(InvalidXmlException.class, () -> OrderXmlParser.parse(body));
    }
}
