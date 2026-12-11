/*
 * CyberSOAP for Java
 * Copyright (C) Satoshi Konno 2002
 */

package org.cybergarage.soap;

import java.io.ByteArrayInputStream;
import org.cybergarage.http.HTTP;
import org.cybergarage.http.HTTPRequest;
import org.cybergarage.http.HTTPResponse;
import org.cybergarage.util.Debug;
import org.cybergarage.xml.Node;
import org.cybergarage.xml.Parser;
import org.cybergarage.xml.ParserException;

/**
 * <p>Represents a SOAP (Simple Object Access Protocol) request message.
 *
 * <p>This class extends HTTPRequest to handle SOAP protocol messages used in UPnP control
 * operations. It provides functionality for creating and parsing SOAP requests with proper XML
 * formatting and SOAP action headers.
 *
 * <p>Key features:
 *
 * <ul>
 * <li>SOAP action header management
 * <li>XML content parsing and generation
 * <li>SOAP envelope and body handling
 * <li>UTF-8 encoding support
 * <li>HTTP protocol integration
 * </ul>
 *
 * <p>This class is used by UPnP control points to send action invocation requests to UPnP devices,
 * enabling remote procedure calls through SOAP messaging over HTTP.
 *
 */
public class SOAPRequest extends HTTPRequest {
    /** <p>Header naming the action a SOAP request carries. */
    private static final String SOAPACTION = HTTP.SOAP_ACTION;

    ////////////////////////////////////////////////
    //	Constructor
    ////////////////////////////////////////////////

    /**
     * <p>Creates a POST request carrying the SOAP content type.
     */
    public SOAPRequest() {
        setContentType(SOAP.CONTENT_TYPE);
        setMethod(HTTP.POST);
    }

    /**
     * <p>Adopts the headers and body of an existing HTTP request.
     *
     * @param httpReq the HTTP request whose headers and body this SOAP request copies
     */
    public SOAPRequest(HTTPRequest httpReq) {
        set(httpReq);
    }

    ////////////////////////////////////////////////
    // SOAPACTION
    ////////////////////////////////////////////////

    /**
     * <p>Set the SOAP action header.
     *
     * @param action the SOAP action to set
     */
    public void setSOAPAction(String action) {
        setStringHeader(SOAPACTION, action);
    }

    /**
     * <p>Return the SOAP action header value.
     *
     * @return the SOAP action header value
     */
    public String getSOAPAction() {
        return getStringHeaderValue(SOAPACTION);
    }

    /**
     * <p>Check if the SOAP action matches the given value.
     *
     * @param value value to compare
     * @return true if the SOAP action matches the given value
     */
    public boolean isSOAPAction(String value) {
        String headerValue = getHeaderValue(SOAPACTION);
        if (headerValue == null) return false;
        if (headerValue.equals(value) == true) return true;
        String soapAction = getSOAPAction();
        if (soapAction == null) return false;
        return soapAction.equals(value);
    }

    ////////////////////////////////////////////////
    //	post
    ////////////////////////////////////////////////

    /**
     * <p>Post a SOAP message to the target host and port.
     *
     * @param host the target host
     * @param port the target port
     * @return the SOAP response
     */
    public SOAPResponse postMessage(String host, int port) {
        HTTPResponse httpRes = post(host, port);

        SOAPResponse soapRes = new SOAPResponse(httpRes);

        byte[] content = soapRes.getContent();
        if (content.length <= 0) return soapRes;

        try {
            ByteArrayInputStream byteIn = new ByteArrayInputStream(content);
            Parser xmlParser = SOAP.getXMLParser();
            Node rootNode = xmlParser.parse(byteIn);
            soapRes.setEnvelopeNode(rootNode);
        } catch (Exception e) {
            Debug.warning(e);
        }

        return soapRes;
    }

    ////////////////////////////////////////////////
    //	Node
    ////////////////////////////////////////////////

    private Node rootNode;

    /**
     * <p>Records the parsed body of the request.
     *
     * @param node the root of the SOAP body
     */
    private void setRootNode(Node node) {
        rootNode = node;
    }

    /**
     * <p>Parses and caches the body if it has not been parsed.
     *
     * @return the root of the SOAP body
     */
    private synchronized Node getRootNode() {
        if (rootNode != null) return rootNode;

        try {
            byte[] content = getContent();
            ByteArrayInputStream contentIn = new ByteArrayInputStream(content);
            Parser parser = SOAP.getXMLParser();
            rootNode = parser.parse(contentIn);
        } catch (ParserException e) {
            Debug.warning(e);
        }

        return rootNode;
    }

    ////////////////////////////////////////////////
    //	XML
    ////////////////////////////////////////////////

    /**
     * <p>Set the SOAP envelope node.
     *
     * @param node the envelope node to set
     */
    public void setEnvelopeNode(Node node) {
        setRootNode(node);
    }

    /**
     * <p>Return the SOAP envelope node.
     *
     * @return the envelope node
     */
    public Node getEnvelopeNode() {
        return getRootNode();
    }

    /**
     * <p>Return the SOAP body node.
     *
     * @return the body node, or null if not available
     */
    public Node getBodyNode() {
        Node envNode = getEnvelopeNode();
        if (envNode == null) return null;
        if (envNode.hasNodes() == false) return null;
        return envNode.getNode(0);
    }

    ////////////////////////////////////////////////
    //	XML Contents
    ////////////////////////////////////////////////

    /**
     * <p>Set the XML content from a node.
     *
     * @param node the node to set as content
     */
    public void setContent(Node node) {
        String conStr = "";
        conStr += SOAP.VERSION_HEADER;
        conStr += "\n";
        conStr += node.toString();
        setContent(conStr);
    }

    ////////////////////////////////////////////////
    //	print
    ////////////////////////////////////////////////

    /**
     * <p>Writes the request and its root element to the debug log.
     */
    public void print() {
        Debug.message(toString());
        if (hasContent() == true) return;
        Node rootElem = getRootNode();
        if (rootElem == null) return;
        Debug.message(rootElem.toString());
    }
}
