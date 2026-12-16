// @vitest-environment node
import { afterEach, describe, expect, it, vi } from 'vitest';
import config from '../vite.config';

const CLIENT_KEY_VARIABLE = 'AGENT_RUNNER_CLIENT_KEY';

// The key is read when the module loads, so each case loads a fresh copy of the config.
async function configWithKey(key: string | undefined) {
  vi.stubEnv(CLIENT_KEY_VARIABLE, key);
  vi.resetModules();
  return (await import('../vite.config')).default;
}

describe('api proxy', () => {
  afterEach(() => vi.unstubAllEnvs());

  it('keepsTheBrowsersHostSoTheControlPlaneSeesASameOriginRequest', () => {
    expect(config.server?.proxy?.['/api']).toMatchObject({
      changeOrigin: false,
    });
  });

  it('isTheSameProxyForDevAndPreview', () => {
    expect(config.preview?.proxy).toBe(config.server?.proxy);
  });

  it('addsTheClientKeyAsABearerHeaderWhenSet', async () => {
    const loaded = await configWithKey('ar_unit-key');

    const proxy = loaded.server?.proxy as Record<string, { headers?: unknown }>;
    expect(proxy['/api']?.headers).toEqual({
      Authorization: 'Bearer ar_unit-key',
    });
  });

  it('addsNoAuthorizationHeaderWhenTheKeyIsUnset', async () => {
    const loaded = await configWithKey(undefined);

    expect(loaded.server?.proxy?.['/api']).not.toHaveProperty('headers');
  });

  it('treatsAnEmptyKeyAsUnset', async () => {
    const loaded = await configWithKey('');

    expect(loaded.server?.proxy?.['/api']).not.toHaveProperty('headers');
  });

  it('rejectsAKeyThatIsNotAValidHeaderValue', async () => {
    const secret = 'ar_bad key';

    const error = await configWithKey(secret).catch((e: unknown) => e);

    expect(error).toBeInstanceOf(Error);
    expect((error as Error).message).toBe(
      'AGENT_RUNNER_CLIENT_KEY is not a valid header value',
    );
  });

  it('rejectsAKeyWithALineBreak', async () => {
    const secret = 'ar_key\r\nX-Injected:1';

    const error = await configWithKey(secret).catch((e: unknown) => e);

    expect(error).toBeInstanceOf(Error);
    expect((error as Error).message).toBe(
      'AGENT_RUNNER_CLIENT_KEY is not a valid header value',
    );
  });
});
