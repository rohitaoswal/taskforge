import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api, ApiError, setUnauthorizedHandler } from './api.js';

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
