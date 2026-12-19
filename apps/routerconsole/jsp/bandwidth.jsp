<%@page contentType="text/html" pageEncoding="UTF-8" trimDirectiveWhitespaces="true" buffer="64kb"%>
<% if (!net.i2p.router.web.ContentOnly.isContentOnly(request)) { %>
<!DOCTYPE HTML>
<% } %>
<%@include file="head.jsi"%>
<jsp:useBean class="net.i2p.router.web.helpers.BandwidthHelper" id="bwHelper" scope="request"/>
<jsp:setProperty name="bwHelper" property="contextId" value="<%=i2pcontextId%>"/>
<%  bwHelper.storeWriter(out);
    if (net.i2p.router.web.ContentOnly.isContentOnly(request)) {
        for (String id : net.i2p.router.web.ContentOnly.requestedIds(request)) {
            bwHelper.renderFragment(id);
        }
    } else {
%>
<%=intl.title("bandwidth")%>
<link rel=stylesheet href=/themes/console/tunnels.css>
<link rel=stylesheet href=/themes/console/tablesort.css>
</head>
<body id=bandwidth>
<%@include file="sidebar.jsi"%>
<h1 class=netwrk><%=intl._t("Router Bandwidth")%></h1>
<div class=main id=bandwidthWrap>
<jsp:getProperty name="bwHelper" property="bandwidthSummary"/>
</div>
<script src=/js/tablesort/sortShared.js></script>
<script src=/js/tablesort/tablesort.js></script>
<script src=/js/bandwidth.js type=module></script>
</body>
</html>
<%  } %>
