import { GeckoViewActorParent } from "resource://gre/modules/GeckoViewActorParent.sys.mjs";

const event = "Antite:Image";
const listeners = new WeakMap();

export class AntiteImageParent extends GeckoViewActorParent {
  receiveMessage({ name, data }) {
    if (name !== "target") return;
    const window = this.window;
    const dispatcher = this.eventDispatcher;
    if (!window || !dispatcher) return;
    let listener = listeners.get(window);
    if (!listener) {
      listener = {
        target: null,
        transfer: null,
        async onEvent(_event, message, callback) {
          const { id, key, kind } = message;
          if (kind === "open") {
            this.transfer = null;
            const target = this.target;
            this.target = null;
            if (target?.key === key && target.actor.browsingContext.currentWindowGlobal === target.actor.manager) {
              this.transfer = { id, actor: target.actor };
            }
          }
          const transfer = this.transfer;
          if (transfer?.id !== id) {
            callback.onSuccess(null);
            return;
          }
          if (kind === "close") this.transfer = null;
          let result;
          try { result = await transfer.actor.sendQuery(kind, message); } catch { result = null; }
          callback.onSuccess(result);
        },
      };
      listeners.set(window, listener);
      dispatcher.registerListener(listener, event);
      window.addEventListener("unload", () => dispatcher.unregisterListener(listener, event), { once: true });
    }
    listener.target = data ? { actor: this, key: data.key } : null;
  }
}
