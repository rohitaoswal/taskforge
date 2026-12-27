export function resolveApiBaseUrl(runtimeConfig, buildTimeUrl) {
  const runtimeUrl =
    runtimeConfig && typeof runtimeConfig.API_BASE_URL === 'string'
      ? runtimeConfig.API_BASE_URL.trim()
      : '';
  const configuredBaseUrl = runtimeUrl || buildTimeUrl || 'http://localhost:8080';
  return configuredBaseUrl.replace(/\/+$/, '');
}

const API_BASE_URL = resolveApiBaseUrl(
  globalThis.__TASKFORGE_CONFIG__,
  import.meta.env.VITE_API_BASE_URL,
);

let unauthorizedHandler = null;

export class ApiError extends Error {
  constructor(message, { status = 0, code = 'REQUEST_FAILED', fieldErrors = {} } = {}) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
    this.code = code;
    this.fieldErrors = fieldErrors || {};
  }
}

export function setUnauthorizedHandler(handler) {
  unauthorizedHandler = handler;
}

function buildUrl(path, query) {
  const normalizedPath = path.startsWith('/') ? path : `/${path}`;
  const url = new URL(`${API_BASE_URL}${normalizedPath}`);
  if (query) {
    Object.entries(query).forEach(([key, value]) => {
      if (value !== undefined && value !== null && value !== '') {
        url.searchParams.set(key, String(value));
      }
    });
  }
  return url.toString();
}

async function readBody(response) {
  const text = await response.text();
  if (!text) {
    return null;
  }
  try {
    return JSON.parse(text);
  } catch {
    return { message: text };
  }
}

export async function apiRequest(
  path,
  { method = 'GET', body, token, query, timeoutMs } = {},
) {
  const headers = {};
  if (body !== undefined) {
    headers['Content-Type'] = 'application/json';
  }
  if (token) {
    headers.Authorization = `Bearer ${token}`;
  }

  let timeoutId;
  const controller = timeoutMs ? new AbortController() : null;
  if (controller) {
    timeoutId = setTimeout(() => controller.abort(), timeoutMs);
  }

  let response;
  try {
    response = await fetch(buildUrl(path, query), {
      method,
      headers,
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: controller ? controller.signal : undefined,
    });
  } catch (error) {
    if (error?.name === 'AbortError') {
      throw new ApiError('The request timed out.', { code: 'REQUEST_TIMEOUT' });
    }
    throw new ApiError('Could not reach the API.', { code: 'NETWORK_ERROR' });
  } finally {
    if (timeoutId) {
      clearTimeout(timeoutId);
    }
  }

  const data = await readBody(response);
  if (!response.ok) {
    const errorData = data && typeof data === 'object' ? data : {};
    const error = new ApiError(
      errorData.message || `The API returned an error (${response.status}).`,
      {
        status: response.status,
        code: errorData.code || 'REQUEST_FAILED',
        fieldErrors: errorData.fieldErrors || {},
      },
    );
    if (response.status === 401 && token && unauthorizedHandler) {
      unauthorizedHandler(error);
    }
    throw error;
  }
  return data;
}

function parseFilename(contentDisposition, fallback) {
  if (!contentDisposition) {
    return fallback;
  }
  const match = /filename="?([^";]+)"?/i.exec(contentDisposition);
  return match ? match[1] : fallback;
}

export async function apiDownload(path, { token, fallbackFilename = 'output.csv' } = {}) {
  const headers = {};
  if (token) {
    headers.Authorization = `Bearer ${token}`;
  }

  let response;
  try {
    response = await fetch(buildUrl(path), { method: 'GET', headers });
  } catch {
    throw new ApiError('Could not reach the API.', { code: 'NETWORK_ERROR' });
  }

  if (!response.ok) {
    let errorData = {};
    try {
      const text = await response.text();
      errorData = text ? JSON.parse(text) : {};
    } catch {
      errorData = {};
    }
    const error = new ApiError(
      errorData.message || `The API returned an error (${response.status}).`,
      {
        status: response.status,
        code: errorData.code || 'REQUEST_FAILED',
        fieldErrors: errorData.fieldErrors || {},
      },
    );
    if (response.status === 401 && token && unauthorizedHandler) {
      unauthorizedHandler(error);
    }
    throw error;
  }

  const blob = await response.blob();
  const filename = parseFilename(
    response.headers && typeof response.headers.get === 'function'
      ? response.headers.get('Content-Disposition')
      : null,
    fallbackFilename,
  );
  return { blob, filename };
}

export function triggerBlobDownload(blob, filename) {
  const url = URL.createObjectURL(blob);
  const link = document.createElement('a');
  link.href = url;
  link.download = filename;
  document.body.appendChild(link);
  link.click();
  link.remove();
  URL.revokeObjectURL(url);
}

export const api = {
  register: (email, password) =>
    apiRequest('/api/auth/register', { method: 'POST', body: { email, password } }),
  login: (email, password) =>
    apiRequest('/api/auth/login', { method: 'POST', body: { email, password } }),

  listJobs: (token, page = 0, size = 10) =>
    apiRequest('/api/jobs', { token, query: { page, size } }),
  getJob: (token, id) => apiRequest(`/api/jobs/${id}`, { token }),
  createJob: (token, payload) =>
    apiRequest('/api/jobs', { method: 'POST', token, body: payload }),
  updateJob: (token, id, payload) =>
    apiRequest(`/api/jobs/${id}`, { method: 'PUT', token, body: payload }),
  enableJob: (token, id) =>
    apiRequest(`/api/jobs/${id}/enable`, { method: 'POST', token }),
  disableJob: (token, id) =>
    apiRequest(`/api/jobs/${id}/disable`, { method: 'POST', token }),
  deleteJob: (token, id) =>
    apiRequest(`/api/jobs/${id}`, { method: 'DELETE', token }),
  triggerJob: (token, id) =>
    apiRequest(`/api/jobs/${id}/trigger`, { method: 'POST', token }),

  listRuns: (token, jobId, { page = 0, size = 10, state = '' } = {}) =>
    apiRequest(`/api/jobs/${jobId}/runs`, { token, query: { page, size, state } }),
  getRun: (token, runId) => apiRequest(`/api/runs/${runId}`, { token }),
  listLogs: (token, runId, page = 0, size = 50) =>
    apiRequest(`/api/runs/${runId}/logs`, { token, query: { page, size } }),
  downloadRunOutput: (token, runId) =>
    apiDownload(`/api/runs/${runId}/output`, {
      token,
      fallbackFilename: `run-${runId}.csv`,
    }),

  previewSchedule: (token, cron, timeZone, count = 5) =>
    apiRequest('/api/schedules/preview', {
      token,
      query: { cron, timeZone, count },
    }),
  listWorkers: (token, page = 0, size = 20) =>
    apiRequest('/api/workers', { token, query: { page, size } }),
  createDiagnosis: (token, runId, force = false) =>
    apiRequest(`/api/runs/${runId}/diagnosis`, {
      method: 'POST',
      token,
      query: force ? { force: 'true' } : undefined,
      timeoutMs: 90000,
    }),
};

export { API_BASE_URL };
