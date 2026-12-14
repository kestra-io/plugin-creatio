package io.kestra.plugin.creatio;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.StringReader;
import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

// Reads the Atom feeds and entries of the OData 3 service: feed/entry/content/m:properties/d:Property, and feed/link[@rel='next'].
final class AtomFeed {
    private static final Pattern WITH_OFFSET = Pattern.compile("(Z|[+-]\\d{2}:\\d{2})$");

    private AtomFeed() {
    }

    static ODataDialect.Page parse(String xml) {
        var factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);

        var rows = new ArrayList<Map<String, Object>>();
        String next = null;
        var path = new ArrayDeque<String>();
        Map<String, Object> row = null;
        var entryDepth = -1;
        var propertiesDepth = -1;
        String name = null;
        String type = null;
        var isNull = false;
        var complex = false;
        var text = new StringBuilder();

        try {
            var reader = factory.createXMLStreamReader(new StringReader(xml));
            try {
                while (reader.hasNext()) {
                    var event = reader.next();
                    if (event == XMLStreamConstants.START_ELEMENT) {
                        var local = reader.getLocalName();
                        var depth = path.size();
                        if (local.equals("entry") && (depth == 0 || (depth == 1 && "feed".equals(path.peek())))) {
                            row = new LinkedHashMap<>();
                            entryDepth = depth;
                        } else if (row != null && local.equals("properties") && depth == entryDepth + 2 && "content".equals(path.peek())) {
                            propertiesDepth = depth;
                        } else if (row != null && propertiesDepth >= 0 && depth == propertiesDepth + 1) {
                            name = local;
                            type = attribute(reader, "type");
                            isNull = "true".equalsIgnoreCase(attribute(reader, "null"));
                            complex = false;
                            text.setLength(0);
                        } else if (name != null && depth > propertiesDepth + 1) {
                            complex = true;
                        } else if (row == null && local.equals("link") && depth == 1 && "feed".equals(path.peek()) && "next".equals(reader.getAttributeValue(null, "rel"))) {
                            next = reader.getAttributeValue(null, "href");
                        }
                        path.push(local);
                    } else if ((event == XMLStreamConstants.CHARACTERS || event == XMLStreamConstants.CDATA) && name != null && path.size() == propertiesDepth + 2) {
                        text.append(reader.getText());
                    } else if (event == XMLStreamConstants.END_ELEMENT) {
                        var local = path.pop();
                        var depth = path.size();
                        if (name != null && depth == propertiesDepth + 1) {
                            row.put(name, complex || isNull ? null : convert(type, text.toString()));
                            name = null;
                        } else if (row != null && local.equals("properties") && depth == propertiesDepth) {
                            propertiesDepth = -1;
                        } else if (row != null && local.equals("entry") && depth == entryDepth) {
                            rows.add(row);
                            row = null;
                        }
                    }
                }
            } finally {
                reader.close();
            }
        } catch (XMLStreamException e) {
            throw new CreatioException("Creatio returned a response that is not a valid Atom XML document: " + e.getMessage(), e);
        }
        return new ODataDialect.Page(rows, next);
    }

    // Same Java types as the JSON read of the OData 4 service.
    static Object convert(String type, String text) {
        if (type == null) {
            return text;
        }
        var value = text.trim();
        try {
            return switch (type) {
                case "Edm.Boolean" -> value.equals("true") || value.equals("1") ? Boolean.TRUE : value.equals("false") || value.equals("0") ? Boolean.FALSE : text;
                case "Edm.Byte", "Edm.SByte", "Edm.Int16", "Edm.Int32" -> Integer.valueOf(value);
                case "Edm.Int64" -> Long.valueOf(value);
                case "Edm.Single", "Edm.Double" -> Double.valueOf(value);
                case "Edm.Decimal" -> new BigDecimal(value);
                case "Edm.DateTime" -> value.contains("T") && !WITH_OFFSET.matcher(value).find() ? value + "Z" : value;
                default -> text;
            };
        } catch (NumberFormatException e) {
            return text;
        }
    }

    private static String attribute(XMLStreamReader reader, String localName) {
        for (var i = 0; i < reader.getAttributeCount(); i++) {
            if (reader.getAttributeLocalName(i).equals(localName)) {
                return reader.getAttributeValue(i);
            }
        }
        return null;
    }
}
