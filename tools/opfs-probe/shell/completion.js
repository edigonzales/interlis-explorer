importScripts('/runtime.js');
const ready = self.TeaVM.wasmGC.load('/xtf.wasm');
self.onmessage = async ({ data }) => {
  try {
    const { exports: api } = await ready;
    if (data.functions !== undefined) return api.setFunctions(data.functions);
    const items = [];
    api.completeSql(data.text, data.pos, items);
    postMessage({ id: data.id, items });
  } catch (error) {
    postMessage({ error: String(error) });
  }
};
