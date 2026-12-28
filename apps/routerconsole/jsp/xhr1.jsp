<%@page contentType="text/html" pageEncoding="UTF-8" trimDirectiveWhitespaces="true" buffer="24kb"%>
<%@page import="net.i2p.router.web.helpers.CacheHeaderHelper" %>
<% if (request.getCharacterEncoding() == null) {request.setCharacterEncoding("UTF-8");}
   String i2pcontextId = request.getParameter("i2p.contextId");
   try {
     if (i2pcontextId != null) {session.setAttribute("i2p.contextId", i2pcontextId);}
     else {i2pcontextId = (String) session.getAttribute("i2p.contextId");}
   } catch (IllegalStateException ise) {}
   response.setHeader("Cache-Control", CacheHeaderHelper.forUri(request.getRequestURI()));
   response.setHeader("Content-Security-Policy", "default-src 'none'");
   response.setHeader("X-XSS-Protection", "1; mode=block");
   response.setHeader("X-Content-Type-Options", "nosniff");
%>
<jsp:useBean class="net.i2p.router.web.CSSHelper" id="intl" scope="request"/>
<jsp:setProperty name="intl" property="contextId" value="<%=i2pcontextId%>"/>
<jsp:useBean class="net.i2p.router.web.NewsHelper" id="newshelper" scope="request"/>
<jsp:setProperty name="newshelper" property="contextId" value="<%=i2pcontextId%>"/>
<% java.io.File fpath = net.i2p.router.web.NewsHelper.newsFile(net.i2p.I2PAppContext.getGlobalContext());%>
<jsp:setProperty name="newshelper" property="page" value="<%=fpath.getAbsolutePath()%>"/>
<jsp:setProperty name="newshelper" property="maxLines" value="300"/>
<% net.i2p.I2PAppContext ctx = net.i2p.I2PAppContext.getGlobalContext();
   String lang = ctx.getProperty("routerconsole.lang", "en");
%>
<!DOCTYPE HTML>
<html lang="<%=lang%>">
<head><meta charset=utf-8>
<meta name=viewport content="width=device-width, initial-scale=1">
<title><%=intl._t("Router Console")%></title></head>
<body id=sb>
<%@include file="xhr1.jsi"%>
</body>
</html>