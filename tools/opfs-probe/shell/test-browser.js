import { chromium, firefox, webkit } from 'playwright';

export const channel = process.env.BROWSER || 'chromium';

export function launchBrowser() {
  const engine = { chromium, firefox, webkit, chrome: chromium, msedge: chromium }[channel];
  return engine.launchPersistentContext('', {
    executablePath: process.env.EXECUTABLE,
    channel: ['chrome', 'msedge'].includes(channel) ? channel : undefined,
  });
}
