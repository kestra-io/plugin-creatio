package io.kestra.plugin.creatio;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

final class EdmMetadata {
    private static final int MAX_INHERITANCE_DEPTH = 8;
    private static final long MAX_BYTES = 64L * 1024 * 1024;
    private static final int MAX_PROPERTIES = 1_000_000;

    private EdmMetadata() {
    }

    private record TypeDefinition(Map<String, String> properties, String baseType) {
    }

    // One streaming pass: the EntityContainer comes after the types in CSDL, so every type is kept until the entity set is known.
    // Elements are matched by local name, so both the OData 4 CSDL and the OData 3 EDMX namespaces work; Creatio's docs only say that $metadata returns XML.
    static Map<String, String> fieldTypes(InputStream xml, String entitySet) throws XMLStreamException {
        var factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);

        var types = new HashMap<String, TypeDefinition>();
        String setType = null;
        var properties = 0;
        var reader = factory.createXMLStreamReader(new LimitedInputStream(xml));
        try {
            Map<String, String> current = null;
            while (reader.hasNext()) {
                var event = reader.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    switch (reader.getLocalName()) {
                        case "EntityType" -> {
                            current = new HashMap<>();
                            types.put(reader.getAttributeValue(null, "Name"), new TypeDefinition(current, simpleName(reader.getAttributeValue(null, "BaseType"))));
                        }
                        case "Property" -> {
                            if (current != null) {
                                if (++properties > MAX_PROPERTIES) {
                                    throw new XMLStreamException("$metadata holds more than " + MAX_PROPERTIES + " properties");
                                }
                                current.put(reader.getAttributeValue(null, "Name"), reader.getAttributeValue(null, "Type"));
                            }
                        }
                        case "EntitySet" -> {
                            if (entitySet.equals(reader.getAttributeValue(null, "Name"))) {
                                setType = simpleName(reader.getAttributeValue(null, "EntityType"));
                            }
                        }
                        default -> {
                        }
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT && reader.getLocalName().equals("EntityType")) {
                    current = null;
                }
            }
        } finally {
            reader.close();
        }

        var result = new HashMap<String, String>();
        var typeName = setType == null ? entitySet : setType;
        var found = false;
        for (var depth = 0; typeName != null && depth < MAX_INHERITANCE_DEPTH; depth++) {
            var definition = types.get(typeName);
            if (definition == null) {
                break;
            }
            found = true;
            definition.properties().forEach(result::putIfAbsent);
            typeName = definition.baseType();
        }
        if (!found) {
            throw new XMLStreamException("Entity '" + entitySet + "' not found in $metadata");
        }
        return result;
    }

    private static String simpleName(String qualified) {
        return qualified == null ? null : qualified.substring(qualified.lastIndexOf('.') + 1);
    }

    private static final class LimitedInputStream extends FilterInputStream {
        private long read;

        LimitedInputStream(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            var value = super.read();
            count(value < 0 ? 0 : 1);
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            var count = super.read(buffer, offset, length);
            count(Math.max(count, 0));
            return count;
        }

        private void count(int bytes) throws IOException {
            read += bytes;
            if (read > MAX_BYTES) {
                throw new IOException("$metadata is larger than " + MAX_BYTES / (1024 * 1024) + " MiB");
            }
        }
    }
}
