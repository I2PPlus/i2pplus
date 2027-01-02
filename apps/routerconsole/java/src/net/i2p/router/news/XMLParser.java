package net.i2p.router.news;

/*
 * Contains code modified from JaxpParser:
 * CyberXML for Java
 * Copyright (C) Satoshi Konno 2004
 * Author: Markus Thurner (http://thoean.com)
 *
 * Contains code modified from Node:
 * CyberXML for Java
 * Copyright (C) Satoshi Konno 2002
 * ****************************************************************
 */

import net.i2p.I2PAppContext;
import net.i2p.util.Log;
import org.cybergarage.xml.Attribute;
import org.cybergarage.xml.Node;
import org.cybergarage.xml.XML;
import org.cybergarage.xml.parser.JaxpParser;
import org.w3c.dom.NamedNodeMap;
import java.util.regex.Pattern;

/**
 * <p>Enhanced XML parser for I2P news content with XHTML support.
 * <p>
 * Extends the base JaxpParser to properly handle mixed text and
 * subnodes in XHTML content while maintaining both output types.
 * Overrides default parsing behavior to ensure correct handling
 * of text nodes and element separation.
 * <p>
 * Provides custom output methods that recognize special text nodes
 * and uses empty entities for self-closing tags to prevent
 * malformed HTML output.
 *
 * @since 0.9.17
 */
public class XMLParser extends JaxpParser {
    /** <p>Matches spaces, tabs and line breaks */
    private static final Pattern WHITESPACE = Pattern.compile("[ \t\r\n]");
    /** <p>Logger for this class. */
    private final Log _log;

    /**
     * <p>DOM node name the parser uses for character data.
     */
    public static final String TEXT_NAME = "#text";

    /**
     * <p>Creates a parser that logs under its own class.
     *
     * @param ctx the context supplying the log manager for this parser
     */
    public XMLParser(I2PAppContext ctx) {
        super();
        _log = ctx.logManager().getLog(XMLParser.class);
    }

    /**
     * <p>Modified from UPnP JaxpParser.
     *
     * @param parentNode null if at top
     * @param rank parse level, only for debug
     * @return the parsed node, or the parent node, unused except at top level
     */
    @Override
    public org.cybergarage.xml.Node parse(Node parentNode, org.w3c.dom.Node domNode, int rank) {
        int domNodeType = domNode.getNodeType();
        String domNodeName = domNode.getNodeName();
        String domNodeValue = domNode.getNodeValue();
        NamedNodeMap attrs = domNode.getAttributes();
        int arrrsLen = (attrs != null) ? attrs.getLength() : 0;

        if (_log.shouldDebug()) {
            String val = domNodeValue != null ?
                         "Text: \"" + domNodeValue.replace("\n", "\\n").replace("\r", "\\r") + '"' :
                         null;
            _log.debug(Log.packRow("XML element at depth " + rank + " -> " + domNodeName,
                                   "Type: " + domNodeType,
                                   "Attributes: " + arrrsLen,
                                   val));
        }

        // I2P -
        // If it's only whitespace, skip it altogether.
        // Only add it to the value if we don't have any other nodes.
        // Otherwise, add it as a node.
        if (domNodeType == org.w3c.dom.Node.TEXT_NODE) {
            if (WHITESPACE.matcher(domNodeValue).replaceAll("").isEmpty()) {
                return parentNode;
            }
            if (!parentNode.hasNodes()) {
                parentNode.addValue(domNodeValue);
                return parentNode;
            }
            // else we will add it as a node below
        } else if (domNodeType != org.w3c.dom.Node.ELEMENT_NODE) {
            return parentNode;
        }

        Node node = new Node();
        node.setName(domNodeName);
        node.setValue(domNodeValue);

        if (parentNode != null) {
            // I2P - take the value and convert it to a text node, if it's not just whitespace
            String oldValue = parentNode.getValue();
            if (oldValue != null && !oldValue.isEmpty()) {
                parentNode.setValue("");
                Node text = new Node();
                text.setName(TEXT_NAME);
                text.setValue(oldValue);
                parentNode.addNode(text);
                if (_log.shouldDebug())
                    _log.debug("Converted value to node");
            }
            parentNode.addNode(node);
        }
        if (domNodeType == org.w3c.dom.Node.TEXT_NODE)
            return parentNode;

        if (attrs != null) {
            for (int n = 0; n < arrrsLen; n++) {
                org.w3c.dom.Node attr = attrs.item(n);
                String attrName = attr.getNodeName();
                String attrValue = attr.getNodeValue();
                node.setAttribute(attrName, attrValue);
            }
        }

        org.w3c.dom.Node child = domNode.getFirstChild();
        if (child == null) {
            node.setValue("");
            return node;
        }
        do{
            parse(node, child, rank+1);
            child = child.getNextSibling();
        } while (child != null);

        return node;
    }

    /**
     * <p>
     * A replacement for {@link org.cybergarage.xml.Node#toString}, which does not recognize #text.
     *
     * @param buf the buffer receiving the XML text of the node and its children
     * @param node the root of the subtree to render
     */
    public static void toString(StringBuilder buf, Node node) {
        output(buf, node, 0);
    }


    /**
     * <p>A replacement for {@link org.cybergarage.xml.Node#output}, which does not recognize #text.
     * Also, we use the empty entity, so &lt;br /&gt; does not turn into &lt;br&gt;&lt;/br&gt;.
     *
     * @param buf the buffer receiving the rendered XML of the node and its children
     * @param node the root of the subtree to render
     * @param indentLevel the nesting depth of this node, incremented per child level,
     *                    currently not rendered
     */
    private static void output(StringBuilder buf, Node node, int indentLevel) {
        String name = node.getName();
        String value = XML.escapeXMLChars(node.getValue());
        if (name.equals(TEXT_NAME)) {
            buf.append(value);
            return;
        }

        buf.append('<').append(name);
        int nAttributes = node.getNAttributes();
        for (int n = 0; n < nAttributes; n++) {
            Attribute attr = node.getAttribute(n);
            buf.append(' ').append(attr.getName()).append("=\"").append(XML.escapeXMLChars(attr.getValue())).append('"');
        }

        // As in Node, output either the nodes or the value.
        // If mixed values and nodes, the values must be text nodes. See parser above.
        if (node.hasNodes()) {
            buf.append('>');
            int nChildNodes = node.getNNodes();
            for (int n = 0; n < nChildNodes; n++) {
                Node cnode = node.getNode(n);
                output(buf, cnode, indentLevel + 1);
            }
            buf.append("</").append(name).append('>');
        } else {
            if (value == null || value.isEmpty()) {
                // space for <br />
                buf.append(" />");
            } else {
                buf.append('>').append(value).append("</").append(name).append('>');
            }
        }
    }
}
