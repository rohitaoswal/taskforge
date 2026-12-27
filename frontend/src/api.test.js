import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  api,
  apiDownload,
  ApiError,
  resolveApiBaseUrl,
  setUnauthorizedHandler,
} from './api.js';

describe('runtime API configuration', () => {
  it('prefers the runtime API_BASE_URL over the build-time value', () => {
    expect(
      resolveApiBaseUrl(
        { API_BASE_URL: ' https://runtime.example.test/api/ ' },
        'https://build.example.test',
      ),
    ).toBe('https://runtime.example.test/api');
  });

  it('uses VITE_API_BASE_URL as the local development fallback', () => {
    expect(resolveApiBaseUrl({ API_BASE_URL: '' }, 'http://127.0.0.1:18080/')).toBe(
      'http://127.0.0.1:18080',
    );
  });

  it('falls back to localhost when neither configuration source is set', () => {
    expect(resolveApiBaseUrl(undefined, undefined)).toBe('http://localhost:8080');
  });
});

function jsonResponse(body, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    text: async () => JSON.stringify(body),
  };
}

describe('api client error handling', () => {
  beforeEach(() => {
    global.fetch = vi.fn();
    setUnauthorizedHandler(null);
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('adds the bearer token and query parameters to requests', async () => {
    global.fetch.mockResolvedValue(
      jsonResponse({ content: [], page: 1, size: 10, totalElements: 0, totalPages: 0 }),
    );

    await api.listJobs('test-token', 1, 10);

    expect(global.fetch).toHaveBeenCalledTimes(1);
    const [url, options] = global.fetch.mock.calls[0];
    expect(url).toBe('http://localhost:8080/api/jobs?page=1&size=10');
    expect(options.headers.Authorization).toBe('Bearer test-token');
  });

  it('turns the standard error envelope into one ApiError', async () => {
    global.fetch.mockResolvedValue(
      jsonResponse(
        {
          code: 'INVALID_JOB_CONFIGURATION',
          message: 'Job configuration validation failed',
          fieldErrors: { 'params.url': 'Host is not allowed' },
        },
        400,
      ),
    );

    await expect(api.createJob('token', {})).rejects.toMatchObject({
      name: 'ApiError',
      status: 400,
      code: 'INVALID_JOB_CONFIGURATION',
      fieldErrors: { 'params.url': 'Host is not allowed' },
    });
  });

  it('reports network and timeout failures without leaking details', async () => {
    global.fetch.mockRejectedValueOnce(new TypeError('connection refused'));
    await expect(api.listJobs('token')).rejects.toMatchObject({
      code: 'NETWORK_ERROR',
      message: 'Could not reach the API.',
    });

    global.fetch.mockRejectedValueOnce(Object.assign(new Error('aborted'), { name: 'AbortError' }));
    await expect(api.createDiagnosis('token', 'run-1')).rejects.toMatchObject({
      code: 'REQUEST_TIMEOUT',
    });
  });

  it('calls the unauthorized handler only when a protected request sends a token', async () => {
    const handler = vi.fn();
    setUnauthorizedHandler(handler);
    global.fetch.mockResolvedValueOnce(
      jsonResponse({ code: 'INVALID_CREDENTIALS', message: 'Invalid email or password' }, 401),
    );

    await expect(api.login('user@example.com', 'wrong')).rejects.toBeInstanceOf(ApiError);
    expect(handler).not.toHaveBeenCalled();

    global.fetch.mockResolvedValueOnce(
      jsonResponse({ code: 'UNAUTHORIZED', message: 'Authentication is required' }, 401),
    );
    await expect(api.getJob('expired-token', 'job-1')).rejects.toBeInstanceOf(ApiError);
    expect(handler).toHaveBeenCalledTimes(1);
  });
});

describe('apiDownload', () => {
  beforeEach(() => {
    global.fetch = vi.fn();
    setUnauthorizedHandler(null);
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('sends the bearer token in a header, not the URL, and returns blob and filename', async () => {
    const blob = new Blob(['a,b\n1,2\n'], { type: 'text/csv' });
    global.fetch.mockResolvedValue({
      ok: true,
      status: 200,
      blob: async () => blob,
      headers: {
        get: (name) =>
          name.toLowerCase() === 'content-disposition'
            ? 'attachment; filename="Report-run-1.csv"'
            : null,
      },
    });

    const result = await api.downloadRunOutput('secret-token', 'run-1');

    const [url, options] = global.fetch.mock.calls[0];
    expect(url).toBe('http://localhost:8080/api/runs/run-1/output');
    expect(url).not.toContain('secret-token');
    expect(options.headers.Authorization).toBe('Bearer secret-token');
    expect(result.filename).toBe('Report-run-1.csv');
    expect(result.blob).toBe(blob);
  });

  it('turns a download error envelope into an ApiError and reports 401', async () => {
    const handler = vi.fn();
    setUnauthorizedHandler(handler);
    global.fetch.mockResolvedValue({
      ok: false,
      status: 404,
      text: async () =>
        JSON.stringify({
          code: 'RUN_OUTPUT_NOT_FOUND',
          message: 'Run has no stored output',
        }),
      headers: { get: () => null },
    });

    await expect(api.downloadRunOutput('token', 'run-1')).rejects.toMatchObject({
      status: 404,
      code: 'RUN_OUTPUT_NOT_FOUND',
      message: 'Run has no stored output',
    });
    expect(handler).not.toHaveBeenCalled();

    global.fetch.mockResolvedValue({
      ok: false,
      status: 401,
      text: async () =>
        JSON.stringify({ code: 'UNAUTHORIZED', message: 'Authentication is required' }),
      headers: { get: () => null },
    });
    await expect(api.downloadRunOutput('expired-token', 'run-1')).rejects.toBeInstanceOf(
      ApiError,
    );
    expect(handler).toHaveBeenCalledTimes(1);
  });
});
