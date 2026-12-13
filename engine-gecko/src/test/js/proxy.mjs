import assert from "node:assert/strict";
import { ProxyFilter } from "../../main/assets/extensions/icons/ProxyFilter.sys.mjs";

let filter;
let ready;
const service = {
  registerChannelFilter(value) { filter = value; },
  unregisterChannelFilter(value) { assert.equal(value, filter); },
  newProxyInfo(...args) { return args; },
  newProxyInfoWithAuth(...args) { return args; },
};
globalThis.Cc = { "@mozilla.org/network/protocol-proxy-service;1": { getService: () => service } };
globalThis.Ci = { nsIProxyInfo: { TRANSPARENT_PROXY_RESOLVES_HOST: 1 } };
globalThis.Cr = { NS_ERROR_PROXY_CONNECTION_REFUSED: 9 };
globalThis.ChromeUtils = { importESModule: () => ({
  EventDispatcher: {
    instance: {
      dispatch(_, data) { ready = data.ready; },
      sendRequestForResult: async () => true,
    },
    for: win => ({ sendRequestForResult: async () => win.route }),
  },
}) };
const module = new ProxyFilter();
assert.equal(ready, true);
const system = {};
async function request(win, blocked = false) {
  let cancelled, answer, count = 0;
  const loadInfo = win ? { browsingContext: { top: { embedderElement: { documentGlobal: win } } } }
    : { loadingPrincipal: { isContentPrincipal: true } };
  await filter.applyFilter({ loadInfo, cancel(code) { cancelled = code; } }, system,
    { onProxyFilterResult(value) { count++; answer = value; } });
  assert.equal(count, 1);
  assert.equal(cancelled, blocked ? 9 : undefined);
  return answer;
}
const tab = { route: { type: "system" } };
assert.equal(await request(tab), system);
tab.route = { type: "direct" };
assert.equal(await request(tab), null);
tab.route = { type: "http", host: "example.com", port: 8080, isolation: "a", authorization: "Basic sample" };
const other = { route: { type: "socks", host: "example.org", port: 1080, user: "test", password: "example", isolation: "b" } };
assert.deepEqual(await Promise.all([request(tab), request(other)]), [
  ["http", "example.com", 8080, "Basic sample", "a", 0, 10, null],
  ["socks", "example.org", 1080, "test", "example", "", "b", 1, 10, null],
]);
tab.route = { type: "block" };
await request(tab, true);
await request({}, true);
await request(null, true);
service.newProxyInfoWithAuth = () => { throw new Error("unavailable"); };
await request(other, true);
module.close();
assert.equal(ready, false);
