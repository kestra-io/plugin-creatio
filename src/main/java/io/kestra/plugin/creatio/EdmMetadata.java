package io.kestra.plugin.creatio;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import java.io.StringReader;
import java.util.HashMap;
import java.util.Map;

final class EdmMetadata {
    private static final int MAX_INHERITANCE_DEPTH = 8;

    private EdmMetadata() {
    }

    private record TypeDefinition(Map<String, String> properties, String baseType, boolean found) {
    }

    // The XML shape follows the OData 4 CSDL; Creatio's docs only say that $metadata returns XML.
    static Map<String, String> fieldTypes(String xml, String entitySet) throws XMLStreamException {
        var typeName = entityTypeOf(xml, entitySet);
        var types = new HashMap<String, String>();
        var found = false;
        for (var depth = 0; typeName != null && depth < MAX_INHERITANCE_DEPTH; depth++) {
            var definition = readType(xml, typeName);
            found |= definition.found();
            definition.properties().forEach(types::putIfAbsent);
            typeName = definition.baseType();
        }
        if (!found) {
            throw new XMLStreamException("Entity '" + entitySet + "' not found in $metadata");
        }
        return types;
    }

    private static XMLInputFactory factory() {
        var factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        return factory;
    }

    private static String simpleName(String qualified) {
        return qualified == null ? null : qualified.substring(qualified.lastIndexOf('.') + 1);
    }

    private static String entityTypeOf(String xml, String entitySet) throws XMLStreamException {
        var reader = factory().createXMLStreamReader(new StringReader(xml));
        try {
            while (reader.hasNext()) {
                if (reader.next() == XMLStreamConstants.START_ELEMENT && reader.getLocalName().equals("EntitySet")
                    && entitySet.equals(reader.getAttributeValue(null, "Name"))) {
                    return simpleName(reader.getAttributeValue(null, "EntityType"));
                }
            }
        } finally {
            reader.close();
        }
        return entitySet;
    }

    private static TypeDefinition readType(String xml, String typeName) throws XMLStreamException {
        var reader = factory().createXMLStreamReader(new StringReader(xml));
        var properties = new HashMap<String, String>();
        try {
            var inside = false;
            String baseType = null;
            while (reader.hasNext()) {
                var event = reader.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    var name = reader.getLocalName();
                    if (name.equals("EntityType") && typeName.equals(reader.getAttributeValue(null, "Name"))) {
                        inside = true;
                        baseType = simpleName(reader.getAttributeValue(null, "BaseType"));
                    } else if (inside && name.equals("Property")) {
                        properties.put(reader.getAttributeValue(null, "Name"), reader.getAttributeValue(null, "Type"));
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT && inside && reader.getLocalName().equals("EntityType")) {
                    return new TypeDefinition(properties, baseType, true);
                }
            }
        } finally {
            reader.close();
        }
        return new TypeDefinition(properties, null, false);
    }
}
