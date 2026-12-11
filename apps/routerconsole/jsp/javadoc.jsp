<%@page contentType="text/html" pageEncoding="UTF-8" trimDirectiveWhitespaces="true" buffer="32kb"%>
<jsp:useBean class="net.i2p.router.web.CSSHelper" id="tester" scope="request"/>
<%
   String i2pcontextId1 = null;
   try {i2pcontextId1 = (String) session.getAttribute("i2p.contextId");}
   catch (IllegalStateException ise) {}
%>
<jsp:setProperty name="tester" property="contextId" value="<%=i2pcontextId1%>"/>
<%
    // The documentation is a tree of static pages under docs/javadoc, served by
    // viewtheme.jsp from /javadoc/. Every link in it is relative, so the frame is
    // pointed at the overview page and the browser resolves the rest under /javadoc/.
    // Not index.html: that is javadoc's own frameset, which nests three more frames
    // inside this one, calls top.loadFrames() on a top window that belongs to the
    // console, and loads frame pages whose stylesheet sits at the tree root where
    // this build keeps it under assets/css/. The overview page is the same content
    // with the documentation's own layout, palette and frame plumbing on it.
    // A build made with the console in mind carries the console's palette link, the
    // framed-page half of the iFrame Resizer and the height marker the host page
    // below measures; a build made without it carries none of those and simply
    // scrolls inside the frame.
    String javadocURL = "/javadoc/overview-summary.html";

    // CSSHelper is also pulled in by head.jsi below...
    boolean testIFrame = tester.allowIFrame(request.getHeader("User-Agent"));
    if (!testIFrame) {
        response.setStatus(301);
        response.setHeader("Location", javadocURL);
        // force commitment
        response.getOutputStream().close();
        return;
    } else {
%>
<!DOCTYPE HTML>
<%@include file="head.jsi"%>
<%=intl.title("API")%>
<style>iframe{display:none;pointer-events:none}</style>
</head>
<body>
<%@include file="sidebar.jsi"%>
<h1 class=hlp><%=intl._t("API Documentation")%> <a href="<%=javadocURL%>" target=_blank title="<%=intl._t("Open in new tab")%>"><span id=newtab><img src="<%=intl.getTheme(request.getHeader("User-Agent"))%>../images/newtab.svg" alt="<%=intl._t("Open in new tab")%>"></span></a></h1>
<div class=main id=javadoc>
<noscript><p class=infohelp id=jsRequired style=margin:10px>Javascript is required to view <a href="<%=javadocURL%>" target=_blank rel=noreferrer>the API documentation</a> in embedded mode.</p></noscript>
<iframe id=javadocframe class=embed src="<%=javadocURL%>" title="<%=intl._t("I2P+ API documentation")%>" width=100% border=0 name=javadocframe>
<%=intl._t("Your browser does not support iFrames.")%>&nbsp;<a href="<%=javadocURL%>"><%=intl._t("Click here to continue.")%></a>
</iframe>
</div>
<script src="/js/iframeResizer/iframeResizer.js"></script>
<script src="/js/iframeResizer/initResizer.js"></script>
<script nonce="<%=cspNonce%>">document.addEventListener("updated", function() {initResizer("javadocframe");});</script>
<script nonce="<%=cspNonce%>">
// The documentation scrolls inside its frame. The resizer sizes the frame to the
// document, which would make the console page itself the scroller and leave the
// sidebar's own scrollbar nowhere to live; capping the frame to the console's window
// gives the framed document a viewport of its own, so the page and the sidebar each
// scroll their own contents and the console's navigation stays put above them. The
// cap is a max-height, not a height: the resizer keeps writing its own height and is
// never fought over it. Measured, not guessed - the frame's distance from the top of
// the document is whatever this theme's header and margins make it.
function fitJavadocFrame() {
  const frame = document.getElementById("javadocframe");
  if (!frame) {return;}
  const top = frame.getBoundingClientRect().top + window.scrollY;
  frame.style.maxHeight = Math.max(300, window.innerHeight - top) + "px";
}
window.addEventListener("resize", fitJavadocFrame);
document.addEventListener("updated", fitJavadocFrame);
fitJavadocFrame();
</script>
<style>iframe{display:block;pointer-events:auto}#javadoc::before{width:100%;animation:fade .3s linear .7s both}#javadocframe{max-height:100vh}</style>
</body>
</html>
<%  } %>
