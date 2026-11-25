import { useState } from 'react';
import ErrorBox from './ErrorBox.jsx';

const JOB_TYPES = ['HTTP', 'EMAIL', 'REPORT'];
const SCHEDULE_KINDS = ['MANUAL', 'ONCE', 'CRON'];
const HTTP_METHODS = ['GET', 'POST', 'PUT', 'PATCH', 'DELETE', 'HEAD', 'OPTIONS'];
const REPORT_NAMES = ['jobs-summary', 'runs-summary', 'workers-summary'];
const FALLBACK_TIME_ZONES = [
  'UTC',
  'America/New_York',
  'America/Los_Angeles',
  'Europe/London',
  'Europe/Berlin',
  'Asia/Kolkata',
  'Asia/Tokyo',
  'Australia/Sydney',
];

function instantToUtcInput(value) {
  if (!value) {
    return '';
  }
  return new Date(value).toISOString().slice(0, 16);
}

function utcInputToInstant(value) {
  if (!value) {
    return null;
  }
  const withSeconds = value.length === 16 ? `${value}:00` : value;
  return new Date(`${withSeconds}Z`).toISOString();
}

function initialValues(job) {
  const params = job?.params || {};
  const headersText =
    params.headers && typeof params.headers === 'object'
      ? JSON.stringify(params.headers, null, 2)
      : '';
  const emailTo = Array.isArray(params.to) ? params.to.join(', ') : params.to || '';
  return {
    name: job?.name || '',
    jobType: job?.jobType || 'HTTP',
    scheduleKind: job?.scheduleKind || 'MANUAL',
    cronExpression: job?.cronExpression || '',
    oneTimeAt: instantToUtcInput(job?.oneTimeAt),
    timeZone: job?.timeZone || 'UTC',
    maxAttempts: job?.maxAttempts ?? 3,
    retryBackoffSeconds: job?.retryBackoffSeconds ?? 60,
    timeoutSeconds: job?.timeoutSeconds ?? 60,
    url: params.url || '',
    method: params.method || 'GET',
    headersText,
    httpBody: job?.jobType === 'HTTP' ? params.body || '' : '',
    emailTo,
    emailSubject: job?.jobType === 'EMAIL' ? params.subject || '' : '',
    emailBody: job?.jobType === 'EMAIL' ? params.body || '' : '',
    reportName: params.reportName || REPORT_NAMES[0],
    version: job?.version ?? null,
  };
}

function timeZoneOptions(selected) {
  let zones = FALLBACK_TIME_ZONES;
  if (typeof Intl.supportedValuesOf === 'function') {
    zones = ['UTC', ...Intl.supportedValuesOf('timeZone')];
  }
  const unique = new Set(zones);
  if (selected) {
    unique.add(selected);
  }
  return [...unique].sort((left, right) => left.localeCompare(right));
}

function parseHeaders(text, errors) {
  if (!text.trim()) {
    return null;
  }
  try {
    const parsed = JSON.parse(text);
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      errors['params.headers'] = 'Headers must be a JSON object.';
      return null;
    }
    for (const [name, value] of Object.entries(parsed)) {
      if (typeof value !== 'string') {
        errors['params.headers'] = `Header ${name} must be a string.`;
        return null;
      }
    }
    return parsed;
  } catch {
    errors['params.headers'] = 'Headers must be valid JSON.';
    return null;
  }
}

function validate(values) {
  const errors = {};
  if (!values.name.trim()) {
    errors.name = 'Name is required.';
  }
  if (!values.timeZone) {
    errors.timeZone = 'Time zone is required.';
  }
  if (values.scheduleKind === 'CRON' && !values.cronExpression.trim()) {
    errors.cronExpression = 'Cron expression is required for a CRON schedule.';
  }
  if (values.scheduleKind === 'ONCE' && !values.oneTimeAt) {
    errors.oneTimeAt = 'Choose a one-time run instant.';
  }

  const maxAttempts = Number(values.maxAttempts);
  if (!Number.isInteger(maxAttempts) || maxAttempts < 1 || maxAttempts > 100) {
    errors.maxAttempts = 'Max attempts must be a whole number from 1 to 100.';
  }
  const backoff = Number(values.retryBackoffSeconds);
  if (!Number.isInteger(backoff) || backoff < 0) {
    errors.retryBackoffSeconds = 'Retry backoff must be zero or a positive whole number.';
  }
  const timeout = Number(values.timeoutSeconds);
  if (!Number.isInteger(timeout) || timeout < 1 || timeout > 86400) {
    errors.timeoutSeconds = 'Timeout must be a whole number from 1 to 86400 seconds.';
  }

  if (values.jobType === 'HTTP') {
    if (!values.url.trim()) {
      errors['params.url'] = 'URL is required.';
    }
    parseHeaders(values.headersText, errors);
  } else if (values.jobType === 'EMAIL') {
    if (!values.emailTo.trim()) {
      errors['params.to'] = 'At least one recipient is required.';
    }
    if (!values.emailSubject.trim()) {
      errors['params.subject'] = 'Subject is required.';
    }
    if (!values.emailBody.trim()) {
      errors['params.body'] = 'Email body is required.';
    }
  } else if (!values.reportName) {
    errors['params.reportName'] = 'Report name is required.';
  }
  return errors;
}

function buildPayload(values, initialJob) {
  const errors = {};
  const sameType = initialJob && initialJob.jobType === values.jobType;
  const params = sameType ? { ...(initialJob.params || {}) } : {};

  if (values.jobType === 'HTTP') {
    params.url = values.url.trim();
    params.method = values.method;
    const headers = parseHeaders(values.headersText, errors);
    if (headers === null) {
      delete params.headers;
    } else {
      params.headers = headers;
    }
    if (values.httpBody !== '') {
      params.body = values.httpBody;
    } else {
      delete params.body;
    }
  } else if (values.jobType === 'EMAIL') {
    params.to = values.emailTo.trim();
    params.subject = values.emailSubject.trim();
    params.body = values.emailBody;
  } else {
    params.reportName = values.reportName;
  }

  const payload = {
    name: values.name.trim(),
    jobType: values.jobType,
    params,
    scheduleKind: values.scheduleKind,
    cronExpression: values.scheduleKind === 'CRON' ? values.cronExpression.trim() : null,
    oneTimeAt: values.scheduleKind === 'ONCE' ? utcInputToInstant(values.oneTimeAt) : null,
    timeZone: values.timeZone,
    maxAttempts: Number(values.maxAttempts),
    retryBackoffSeconds: Number(values.retryBackoffSeconds),
    timeoutSeconds: Number(values.timeoutSeconds),
  };
  if (initialJob) {
    payload.version = values.version;
  }
  return payload;
}

export default function JobForm({
  initialJob,
  mode,
  saving,
  serverError,
  onSubmit,
  onPreview,
  onCancel,
}) {
  const [values, setValues] = useState(() => initialValues(initialJob));
  const [errors, setErrors] = useState({});
  const [preview, setPreview] = useState(null);
  const [previewError, setPreviewError] = useState(null);
  const [previewLoading, setPreviewLoading] = useState(false);

  const serverFields = serverError?.fieldErrors || {};
  const zones = timeZoneOptions(values.timeZone);

  function update(field, value) {
    setValues((current) => ({ ...current, [field]: value }));
    setErrors((current) => {
      if (!current[field]) {
        return current;
      }
      const next = { ...current };
      delete next[field];
      return next;
    });
  }

  function errorFor(field) {
    if (errors[field]) {
      return errors[field];
    }
    if (field === 'params.headers') {
      const nested = Object.entries(serverFields).find(([key]) =>
        key.startsWith('params.headers'),
      );
      if (nested) {
        return nested[1];
      }
    }
    return serverFields[field] || '';
  }

  function errorId(field) {
    return `${field.replaceAll('.', '-')}-error`;
  }

  function ariaProps(field) {
    const message = errorFor(field);
    return {
      'aria-invalid': message ? 'true' : undefined,
      'aria-describedby': message ? errorId(field) : undefined,
    };
  }

  function handleSubmit(event) {
    event.preventDefault();
    const validationErrors = validate(values);
    if (Object.keys(validationErrors).length > 0) {
      setErrors(validationErrors);
      return;
    }
    setErrors({});
    onSubmit(buildPayload(values, initialJob));
  }

  async function handlePreview() {
    if (!values.cronExpression.trim()) {
      setErrors((current) => ({
        ...current,
        cronExpression: 'Cron expression is required for a schedule preview.',
      }));
      return;
    }
    setPreviewLoading(true);
    setPreviewError(null);
    setPreview(null);
    try {
      setPreview(await onPreview(values.cronExpression.trim(), values.timeZone));
    } catch (error) {
      setPreviewError(error);
    } finally {
      setPreviewLoading(false);
    }
  }

  function renderError(field) {
    const message = errorFor(field);
    return message ? (
      <p className="field-error" id={errorId(field)}>
        {message}
      </p>
    ) : null;
  }

  const toProps = ariaProps('params.to');
  const subjectProps = ariaProps('params.subject');
  const emailBodyProps = ariaProps('params.body');
  const urlProps = ariaProps('params.url');
  const headersProps = ariaProps('params.headers');

  return (
    <form className="form-card" onSubmit={handleSubmit} noValidate>
      <div className="form-grid">
        <div className="field">
          <label htmlFor="job-name">Name</label>
          <input
            id="job-name"
            value={values.name}
            onChange={(event) => update('name', event.target.value)}
            {...ariaProps('name')}
          />
          {renderError('name')}
        </div>

        <div className="field">
          <label htmlFor="job-type">Job type</label>
          <select
            id="job-type"
            value={values.jobType}
            onChange={(event) => update('jobType', event.target.value)}
          >
            {JOB_TYPES.map((type) => (
              <option key={type} value={type}>
                {type}
              </option>
            ))}
          </select>
        </div>
      </div>

      <fieldset>
        <legend>{values.jobType} settings</legend>
        {values.jobType === 'HTTP' && (
          <div className="form-grid">
            <div className="field wide">
              <label htmlFor="http-url">URL</label>
              <input
                id="http-url"
                value={values.url}
                onChange={(event) => update('url', event.target.value)}
                aria-invalid={urlProps['aria-invalid']}
                aria-describedby={urlProps['aria-describedby']}
              />
              {renderError('params.url')}
            </div>
            <div className="field">
              <label htmlFor="http-method">HTTP method</label>
              <select
                id="http-method"
                value={values.method}
                onChange={(event) => update('method', event.target.value)}
              >
                {HTTP_METHODS.map((method) => (
                  <option key={method} value={method}>
                    {method}
                  </option>
                ))}
              </select>
            </div>
            <div className="field wide">
              <label htmlFor="http-headers">Headers (JSON)</label>
              <textarea
                id="http-headers"
                rows="4"
                value={values.headersText}
                onChange={(event) => update('headersText', event.target.value)}
                aria-invalid={headersProps['aria-invalid']}
                aria-describedby={headersProps['aria-describedby']}
              />
              <p className="hint">
                Secret values are hidden as [REDACTED]. Leave that placeholder unchanged to keep
                the stored value.
              </p>
              {renderError('params.headers')}
            </div>
            <div className="field wide">
              <label htmlFor="http-body">Request body</label>
              <textarea
                id="http-body"
                rows="3"
                value={values.httpBody}
                onChange={(event) => update('httpBody', event.target.value)}
              />
            </div>
          </div>
        )}

        {values.jobType === 'EMAIL' && (
          <div className="form-grid">
            <div className="field wide">
              <label htmlFor="email-to">Recipients</label>
              <input
                id="email-to"
                value={values.emailTo}
                onChange={(event) => update('emailTo', event.target.value)}
                placeholder="first@example.com, second@example.com"
                aria-invalid={toProps['aria-invalid']}
                aria-describedby={toProps['aria-describedby']}
              />
              {renderError('params.to')}
            </div>
            <div className="field wide">
              <label htmlFor="email-subject">Subject</label>
              <input
                id="email-subject"
                value={values.emailSubject}
                onChange={(event) => update('emailSubject', event.target.value)}
                aria-invalid={subjectProps['aria-invalid']}
                aria-describedby={subjectProps['aria-describedby']}
              />
              {renderError('params.subject')}
            </div>
            <div className="field wide">
              <label htmlFor="email-body">Email body</label>
              <textarea
                id="email-body"
                rows="5"
                value={values.emailBody}
                onChange={(event) => update('emailBody', event.target.value)}
                aria-invalid={emailBodyProps['aria-invalid']}
                aria-describedby={emailBodyProps['aria-describedby']}
              />
              {renderError('params.body')}
            </div>
          </div>
        )}

        {values.jobType === 'REPORT' && (
          <div className="field">
            <label htmlFor="report-name">Report</label>
            <select
              id="report-name"
              value={values.reportName}
              onChange={(event) => update('reportName', event.target.value)}
            >
              {REPORT_NAMES.map((name) => (
                <option key={name} value={name}>
                  {name}
                </option>
              ))}
            </select>
          </div>
        )}
      </fieldset>

      <fieldset>
        <legend>Schedule</legend>
        <div className="form-grid">
          <div className="field">
            <label htmlFor="schedule-kind">Schedule kind</label>
            <select
              id="schedule-kind"
              value={values.scheduleKind}
              onChange={(event) => update('scheduleKind', event.target.value)}
            >
              {SCHEDULE_KINDS.map((kind) => (
                <option key={kind} value={kind}>
                  {kind}
                </option>
              ))}
            </select>
          </div>
          <div className="field">
            <label htmlFor="time-zone">Time zone</label>
            <select
              id="time-zone"
              value={values.timeZone}
              onChange={(event) => update('timeZone', event.target.value)}
            >
              {zones.map((zone) => (
                <option key={zone} value={zone}>
                  {zone}
                </option>
              ))}
            </select>
          </div>
          {values.scheduleKind === 'CRON' && (
            <div className="field wide">
              <label htmlFor="cron-expression">Cron expression</label>
              <input
                id="cron-expression"
                value={values.cronExpression}
                onChange={(event) => update('cronExpression', event.target.value)}
                placeholder="0 30 2 * * *"
                {...ariaProps('cronExpression')}
              />
              {renderError('cronExpression')}
              <div className="preview-row">
                <button
                  type="button"
                  className="secondary"
                  onClick={handlePreview}
                  disabled={previewLoading}
                >
                  {previewLoading ? 'Calculating…' : 'Preview next runs'}
                </button>
              </div>
              {previewError && <ErrorBox error={previewError} />}
              {preview && (
                <div className="preview-results">
                  <strong>Next runs</strong>
                  {preview.nextRunTimes.length === 0 ? (
                    <p className="muted">No future run times.</p>
                  ) : (
                    <ul>
                      {preview.nextRunTimes.map((item) => (
                        <li key={item.utc}>
                          {item.utc} <span className="muted">({item.local})</span>
                        </li>
                      ))}
                    </ul>
                  )}
                </div>
              )}
            </div>
          )}
          {values.scheduleKind === 'ONCE' && (
            <div className="field wide">
              <label htmlFor="one-time-at">One-time run (UTC)</label>
              <input
                id="one-time-at"
                type="datetime-local"
                value={values.oneTimeAt}
                onChange={(event) => update('oneTimeAt', event.target.value)}
                {...ariaProps('oneTimeAt')}
              />
              {renderError('oneTimeAt')}
            </div>
          )}
          {values.scheduleKind === 'MANUAL' && (
            <p className="hint wide">MANUAL jobs run only when you trigger them.</p>
          )}
        </div>
      </fieldset>

      <fieldset>
        <legend>Execution limits</legend>
        <div className="form-grid three">
          <div className="field">
            <label htmlFor="max-attempts">Max attempts</label>
            <input
              id="max-attempts"
              type="number"
              min="1"
              max="100"
              value={values.maxAttempts}
              onChange={(event) => update('maxAttempts', event.target.value)}
              {...ariaProps('maxAttempts')}
            />
            {renderError('maxAttempts')}
          </div>
          <div className="field">
            <label htmlFor="retry-backoff">Retry backoff (seconds)</label>
            <input
              id="retry-backoff"
              type="number"
              min="0"
              value={values.retryBackoffSeconds}
              onChange={(event) => update('retryBackoffSeconds', event.target.value)}
              {...ariaProps('retryBackoffSeconds')}
            />
            {renderError('retryBackoffSeconds')}
          </div>
          <div className="field">
            <label htmlFor="timeout-seconds">Timeout (seconds)</label>
            <input
              id="timeout-seconds"
              type="number"
              min="1"
              max="86400"
              value={values.timeoutSeconds}
              onChange={(event) => update('timeoutSeconds', event.target.value)}
              {...ariaProps('timeoutSeconds')}
            />
            {renderError('timeoutSeconds')}
          </div>
        </div>
      </fieldset>

      <div className="form-actions">
        <button type="submit" disabled={saving}>
          {saving ? 'Saving…' : mode === 'edit' ? 'Save changes' : 'Create job'}
        </button>
        <button type="button" className="secondary" onClick={onCancel} disabled={saving}>
          Cancel
        </button>
      </div>
    </form>
  );
}
