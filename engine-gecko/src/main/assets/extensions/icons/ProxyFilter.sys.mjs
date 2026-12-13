export class ProxyFilter {
  constructor() {
    const { EventDispatcher } = ChromeUtils.importESModule("resource://gre/modules/Messaging.sys.mjs");
    this.bridge = EventDispatcher.instance;
    this.service = Cc["@mozilla.org/network/protocol-proxy-service;1"].getService(Ci.nsIProtocolProxyService);
    this.filter = {
      applyFilter: async (channel, original, result) => {
        let proxy = original;
        try {
          const info = channel.loadInfo;
          const context = info.browsingContext || info.frameBrowsingContext ||
            (info.browserId && BrowsingContext.getCurrentTopByBrowserId(info.browserId));
          if (!context) {
            if (info.loadingPrincipal?.isContentPrincipal || info.triggeringPrincipal?.isContentPrincipal) {
              const enabled = await this.bridge.sendRequestForResult("Antite:ProxyConfigured", {});
              if (enabled) throw new Error("Missing tab");
            }
            return;
          }
          const win = context.top.embedderElement?.documentGlobal;
          const route = await EventDispatcher.for(win).sendRequestForResult("Antite:Proxy", {});
          if (route.type === "system") return;
          if (route.type === "direct") {
            proxy = null;
            return;
          }
          if (route.type === "socks") {
            proxy = this.service.newProxyInfoWithAuth("socks", route.host, route.port,
              route.user, route.password, "", route.isolation, Ci.nsIProxyInfo.TRANSPARENT_PROXY_RESOLVES_HOST, 10, null);
          } else if (route.type === "http") {
            proxy = this.service.newProxyInfo("http", route.host, route.port,
              route.authorization || "", route.isolation, 0, 10, null);
          } else {
            throw new Error("Invalid proxy");
          }
          if (!proxy) throw new Error("Proxy unavailable");
        } catch {
          channel.cancel(Cr.NS_ERROR_PROXY_CONNECTION_REFUSED ?? Cr.NS_ERROR_FAILURE);
        } finally {
          result.onProxyFilterResult(proxy);
        }
      },
    };
    this.service.registerChannelFilter(this.filter, 0);
    this.bridge.dispatch("Antite:ProxyReady", { ready: true });
  }

  close() {
    this.bridge.dispatch("Antite:ProxyReady", { ready: false });
    this.service.unregisterChannelFilter(this.filter);
  }
}
