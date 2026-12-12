import { NetUtil } from "resource://gre/modules/NetUtil.sys.mjs";

function key(url) {
  let n = 0;
  for (let i = 0; i < url.length; i++) n = (Math.imul(31, n) + url.charCodeAt(i)) | 0;
  return `${url.length}:${n}`;
}

function cached(node, src) {
  const uri = Services.io.newURI(src);
  const local = uri.schemeIs("blob") || uri.schemeIs("data");
  if (!local && !uri.schemeIs("http") && !uri.schemeIs("https")) return Promise.resolve(null);
  const channel = NetUtil.newChannel({ uri, loadingNode: node,
    securityFlags: Ci.nsILoadInfo.SEC_ALLOW_CROSS_ORIGIN_INHERITS_SEC_CONTEXT,
    contentPolicyType: Ci.nsIContentPolicy.TYPE_IMAGE });
  channel.loadFlags |= Ci.nsIChannel.LOAD_BYPASS_SERVICE_WORKER;
  if (!local) channel.loadFlags |= Ci.nsIRequest.LOAD_FROM_CACHE | Ci.nsIRequest.LOAD_ONLY_FROM_CACHE;
  return new Promise(resolve => {
    NetUtil.asyncFetch(channel, (input, status, request) => {
      try {
        if (Components.isSuccessCode(status) && request.contentType.startsWith("image/") && input.available() > 0) {
          resolve({ input, type: request.contentType });
          return;
        }
      } catch { }
      input?.close();
      resolve(null);
    });
  });
}

export class AntiteImageChild extends JSWindowActorChild {
  handleEvent(event) {
    if (!event.isTrusted) return;
    const node = event.composedPath().find(part => part instanceof this.contentWindow.HTMLImageElement);
    const src = node?.currentSrc;
    this.target = null;
    if (src && node.complete && node.naturalWidth) {
      const sourceKey = src.startsWith("blob:") && !URL.isBoundToBlob(src) ? null : key(src);
      this.target = { node, src, key: sourceKey };
    }
    this.sendAsyncMessage("target", this.target ? { key: this.target.key } : null);
  }

  close(id) {
    if (this.id !== id) return;
    this.id = null;
    this.stream?.close();
    this.stream = null;
  }

  async receiveMessage({ name, data }) {
    const { id, key: expected } = data;
    if (name === "open") {
      this.close(this.id);
      const target = this.target;
      this.target = null;
      if (!target || target.key !== expected || target.node.currentSrc !== target.src) return null;
      this.id = id;
      let result;
      if (target.key !== null) {
        try { result = await cached(target.node, target.src); } catch { result = null; }
      }
      if (this.id !== id) {
        result?.input.close();
        return null;
      }
      if (!result) {
        const image = target.node.getRequest(target.node.CURRENT_REQUEST)?.image;
        if (!image) return null;
        const tools = Cc["@mozilla.org/image/tools;1"].getService(Ci.imgITools);
        result = { input: tools.encodeImage(image, "image/png"), type: "image/png" };
      }
      this.stream = Cc["@mozilla.org/binaryinputstream;1"].createInstance(Ci.nsIBinaryInputStream);
      this.stream.setInputStream(result.input);
      this.remaining = this.stream.available();
      return { type: result.type, size: this.remaining };
    }
    if (name === "close") {
      this.close(id);
      return null;
    }
    if (this.id !== id || !this.stream) return null;
    const count = Math.min(this.remaining, 49152);
    this.remaining -= count;
    return { chunk: count ? this.contentWindow.btoa(this.stream.readBytes(count)) : "" };
  }

  didDestroy() {
    this.close(this.id);
    this.target = null;
  }
}
