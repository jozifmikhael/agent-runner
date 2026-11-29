// @vitest-environment node
import { describe, expect, it } from 'vitest';
import config from '../vite.config';

describe('api proxy', () => {
  it('keepsTheBrowsersHostSoTheControlPlaneSeesASameOriginRequest', () => {
    expect(config.server?.proxy?.['/api']).toMatchObject({
      changeOrigin: false,
    });
  });

  it('isTheSameProxyForDevAndPreview', () => {
    expect(config.preview?.proxy).toBe(config.server?.proxy);
  });
});
