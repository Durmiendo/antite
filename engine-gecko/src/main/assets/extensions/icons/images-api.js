var antiteImages = class extends ExtensionAPI {
  onStartup() {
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
    ChromeUtils.unregisterWindowActor("AntiteImage");
  }
};
