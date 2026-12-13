var antiteImages = class extends ExtensionAPI {
  onStartup() {
    const { ProxyFilter } = ChromeUtils.importESModule("resource://android/assets/extensions/icons/ProxyFilter.sys.mjs");
    this.proxy = new ProxyFilter();
    ChromeUtils.registerWindowActor("AntiteImage", {
      allFrames: true,
      messageManagerGroups: ["browsers"],
      safeForUntrustedWebProcess: true,
      matches: ["<all_urls>"],
      parent: { esModuleURI: "resource://android/assets/extensions/icons/AntiteImageParent.sys.mjs" },
      child: {
        esModuleURI: "resource://android/assets/extensions/icons/AntiteImageChild.sys.mjs",
        events: { contextmenu: { mozSystemGroup: true } },
      },
    });
  }

  onShutdown() {
    this.proxy.close();
    ChromeUtils.unregisterWindowActor("AntiteImage");
  }
};
