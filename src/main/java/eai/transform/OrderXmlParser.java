package eai.transform;

import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 요청 본문을 주문자와 상품 목록으로 읽는다. 값이 올바른지는 OrderAssembler가 검사한다. */
public final class OrderXmlParser {

    /** EUC-KR을 포함하면서 "똠"처럼 EUC-KR에 없는 한글도 읽는다. */
    private static final Charset MS949 = Charset.forName("MS949");

    private static final List<String> HEADER_FIELDS = List.of("USER_ID", "NAME", "ADDRESS");
    private static final List<String> ITEM_FIELDS = List.of("USER_ID", "ITEM_ID", "ITEM_NAME", "PRICE");

    private OrderXmlParser() {
    }

    public static OrderXml parse(byte[] body) throws InvalidXmlException {
        List<Map<String, List<String>>> headers = new ArrayList<>();
        List<Map<String, List<String>>> items = new ArrayList<>();
        for (Element block : childElements(readRoot(decode(body)))) {
            // 모르는 항목은 무시하므로, 그 안에 든 주문까지 흔적 없이 빠지지 않게 깊이와 관계없이 찾는다.
            if (contains(block, "HEADER") || contains(block, "ITEM")) {
                throw new InvalidXmlException("HEADER나 ITEM이 다른 태그 안에 있습니다.");
            }
            switch (block.getTagName()) {
                case "HEADER" -> headers.add(readFields(block, HEADER_FIELDS));
                case "ITEM" -> items.add(readFields(block, ITEM_FIELDS));
                default -> throw new InvalidXmlException("HEADER와 ITEM이 아닌 최상위 태그가 있습니다.");
            }
        }
        return new OrderXml(headers, items);
    }

    private static boolean contains(Element block, String tagName) {
        return block.getElementsByTagName(tagName).item(0) != null;
    }

    private static String decode(byte[] body) throws InvalidXmlException {
        String xml = decodeStrictly(body, MS949);
        if (xml == null) {
            throw new InvalidXmlException("EUC-KR로 읽을 수 없는 글자가 있습니다.");
        }
        // UTF-8 한글은 글자 수가 짝수면 MS949로도 오류 없이 읽힐 때가 있다. 그대로 두면 깨진 이름이 저장된다.
        // 영문과 숫자만 있으면 두 인코딩의 결과가 같으므로 문제가 없다.
        String utf8 = decodeStrictly(body, StandardCharsets.UTF_8);
        if (utf8 != null && !utf8.equals(xml)) {
            throw new InvalidXmlException("본문이 EUC-KR이 아니라 UTF-8로 보입니다.");
        }
        return xml;
    }

    /** 맞지 않는 바이트가 있으면 null. new String()은 그런 바이트를 다른 글자로 조용히 바꾼다. */
    private static String decodeStrictly(byte[] body, Charset charset) {
        try {
            return charset.newDecoder().decode(ByteBuffer.wrap(body)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    private static Element readRoot(String xml) throws InvalidXmlException {
        // 본문에 최상위 태그가 없어 그대로는 XML이 아니다. 줄 번호가 밀리지 않도록 줄을 바꾸지 않는다.
        InputSource source = new InputSource(new StringReader("<ORDERS>" + xml + "</ORDERS>"));
        try {
            return newDocumentBuilder().parse(source).getDocumentElement();
        } catch (SAXParseException e) {
            // 원래 메시지에는 본문 일부가 들어갈 수 있어 줄 번호만 옮긴다.
            throw new InvalidXmlException("XML 형식이 잘못되었습니다. " + e.getLineNumber() + "번째 줄을 확인하세요.");
        } catch (SAXException e) {
            throw new InvalidXmlException("XML 형식이 잘못되었습니다.");
        } catch (IOException e) {
            throw new UncheckedIOException("메모리에 있는 XML을 읽지 못했습니다.", e);
        }
    }

    /**
     * 본문은 감싸서 읽으므로 DOCTYPE이 있으면 이 설정이 없어도 문법 오류가 된다.
     * 읽는 방법이 바뀌어도 안전하도록 따로 막고, 테스트에서 직접 확인한다.
     */
    static DocumentBuilder newDocumentBuilder() {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        // CDATA를 일반 글자로 바꿔, 태그 밖에 있는 CDATA도 childElements가 찾게 한다.
        factory.setCoalescing(true);
        try {
            // 외부 엔티티는 DOCTYPE 안에서만 선언할 수 있어, DOCTYPE을 막으면 함께 막힌다.
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            DocumentBuilder builder = factory.newDocumentBuilder();
            // 기본 처리기는 본문 일부가 든 오류를 콘솔에 출력한다.
            builder.setErrorHandler(new DefaultHandler());
            return builder;
        } catch (ParserConfigurationException e) {
            throw new IllegalStateException("XML 파서를 준비하지 못했습니다.", e);
        }
    }

    private static Map<String, List<String>> readFields(Element block, List<String> names) throws InvalidXmlException {
        Map<String, List<String>> fields = new HashMap<>();
        for (Element field : childElements(block)) {
            String name = field.getTagName();
            if (names.contains(name)) {
                fields.computeIfAbsent(name, key -> new ArrayList<>()).add(readValue(field));
            }
        }
        return fields;
    }

    private static String readValue(Element field) throws InvalidXmlException {
        for (Node node = field.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element) {
                throw new InvalidXmlException("값 안에 다른 태그가 있습니다.");
            }
        }
        return field.getTextContent().strip();
    }

    /** 태그만 있어야 하는 곳의 자식 태그. 글자가 섞여 있으면 잘린 데이터일 수 있어 거부한다. */
    private static List<Element> childElements(Element parent) throws InvalidXmlException {
        List<Element> elements = new ArrayList<>();
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element) {
                elements.add(element);
            } else if (node.getNodeType() == Node.TEXT_NODE && !node.getTextContent().isBlank()) {
                throw new InvalidXmlException("태그 밖에 글자가 있습니다.");
            }
        }
        return elements;
    }
}
