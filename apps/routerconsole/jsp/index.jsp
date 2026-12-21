<%@page pageEncoding="UTF-8" %><%
/*
 * USE CAUTION WHEN EDITING
 * Trailing whitespace OR NEWLINE on the last line will cause
 * IllegalStateExceptions !!!
 *
 * Do not tag this file for translation.
 */
    response.setStatus(307);
    // A temporary redirect advertised immutable for thirty days is a
    // contradiction: the browser stops asking, and this console decides
    // where / lands. The response is empty, so asking again is free.
    response.setHeader("Cache-Control", "private, no-cache");
    response.setHeader("Location", "/home");
    // force commitment
    response.getOutputStream().close();
%>