import { useCallback, useEffect, useState } from 'react';
import { Link, useParams } from 'react-router-dom';
import { api, triggerBlobDownload } from '../api.js';
import DiagnosisPanel from '../components/DiagnosisPanel.jsx';
import ErrorBox from '../components/ErrorBox.jsx';
import Pagination from '../components/Pagination.jsx';
import StatusBadge from '../components/StatusBadge.jsx';
import { formatInstant, shortId } from '../format.js';

export default function RunDetailPage({ token }) {
  const { id } = useParams();
  const [run, setRun] = useState(null);
  const [runLoading, setRunLoading] = useState(true);
  const [runError, setRunError] = useState(null);
  const [logs, setLogs] = useState(null);
  const [logsPage, setLogsPage] = useState(0);
  const [logsLoading, setLogsLoading] = useState(true);
  const [logsError, setLogsError] = useState(null);
  const [downloading, setDownloading] = useState(false);
  const [downloadError, setDownloadError] = useState(null);

  useEffect(() => {
    let active = true;
    setRunLoading(true);
    setRunError(null);
    api
      .getRun(token, id)
      .then((result) => {
        if (active) {
          setRun(result);
        }
      })
      .catch((error) => {
        if (active) {
          setRunError(error);
        }
      })
      .finally(() => {
        if (active) {
          setRunLoading(false);
        }
      });
    return () => {
      active = false;
    };
  }, [id, token]);

  const loadLogs = useCallback(async () => {
    setLogsLoading(true);
    setLogsError(null);
    try {
      setLogs(await api.listLogs(token, id, logsPage, 50));
    } catch (error) {
      setLogsError(error);
    } finally {
      setLogsLoading(false);
    }
  }, [id, logsPage, token]);

  useEffect(() => {
    loadLogs();
  }, [loadLogs]);

  async function handleDownload() {
    setDownloading(true);
    setDownloadError(null);
    try {
      const { blob, filename } = await api.downloadRunOutput(token, id);
      triggerBlobDownload(blob, filename);
    } catch (error) {
      setDownloadError(error);
    } finally {
      setDownloading(false);
    }
  }

  if (runLoading) {
    return <p className="loading">Loading run…</p>;
  }
  if (runError) {
    return <ErrorBox error={runError} />;
  }
  if (!run) {
    return <p className="empty-state">Run not found.</p>;
  }

  return (
    <section>
      <div className="page-heading">
        <div>
          <h1>Run {shortId(run.id)}</h1>
          <p className="muted">
            Job <Link to={`/jobs/${run.jobId}`}>{shortId(run.jobId)}</Link>
          </p>
        </div>
        <StatusBadge status={run.state} />
      </div>

      <div className="summary-card">
        <div>
          <span className="label">Trigger</span>
          <strong>{run.triggerKind}</strong>
        </div>
        <div>
          <span className="label">Attempts</span>
          <strong>
            {run.attemptCount} / {run.maxAttempts}
          </strong>
        </div>
        <div>
          <span className="label">Started</span>
          <strong>{formatInstant(run.startedAt)}</strong>
        </div>
        <div>
          <span className="label">Finished</span>
          <strong>{formatInstant(run.finishedAt)}</strong>
        </div>
        <div>
          <span className="label">Scheduled for</span>
          <strong>{formatInstant(run.scheduledFor || run.createdAt)}</strong>
        </div>
        <div>
          <span className="label">Next attempt</span>
          <strong>{formatInstant(run.nextAttemptAt)}</strong>
        </div>
      </div>

      {run.errorMessage && (
        <div className="run-error">
          <h2>Error</h2>
          <pre>{run.errorMessage}</pre>
        </div>
      )}
      {run.resultSummary && (
        <div className="result-summary">
          <h2>Result summary</h2>
          <p>{run.resultSummary}</p>
        </div>
      )}
      {run.resultOutputAvailable && (
        <section className="result-output">
          <div className="result-output-header">
            <h2>Result output preview</h2>
            <button type="button" onClick={handleDownload} disabled={downloading}>
              {downloading ? 'Downloading…' : 'Download CSV'}
            </button>
          </div>
          {run.resultOutputPreview && (
            <pre className="output-preview">{run.resultOutputPreview}</pre>
          )}
          <ErrorBox error={downloadError} />
        </section>
      )}

      {run.state === 'DEAD' && (
        <section className="panel">
          <h2>Failure explanation</h2>
          <DiagnosisPanel onDiagnose={() => api.createDiagnosis(token, id)} />
        </section>
      )}

      <section className="panel">
        <h2>Attempts</h2>
        {run.attempts.length === 0 ? (
          <p className="empty-state">No attempts have started yet.</p>
        ) : (
          <div className="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>Attempt</th>
                  <th>Status</th>
                  <th>Worker</th>
                  <th>Started</th>
                  <th>Finished</th>
                  <th>Error summary</th>
                </tr>
              </thead>
              <tbody>
                {run.attempts.map((attempt) => (
                  <tr key={attempt.id}>
                    <td>{attempt.attemptNo}</td>
                    <td>
                      <StatusBadge status={attempt.status} />
                    </td>
                    <td title={attempt.workerId || ''}>
                      {shortId(attempt.workerId)}
                    </td>
                    <td>{formatInstant(attempt.startedAt)}</td>
                    <td>{formatInstant(attempt.finishedAt)}</td>
                    <td className="error-cell">{attempt.errorMessage || '—'}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </section>

      <section className="panel">
        <h2>Logs</h2>
        <ErrorBox error={logsError} />
        {logsLoading && !logs ? (
          <p className="loading">Loading logs…</p>
        ) : logs && logs.content.length === 0 ? (
          <p className="empty-state">No logs for this run yet.</p>
        ) : logs ? (
          <>
            <ol className="log-list">
              {logs.content.map((log) => (
                <li key={log.id}>
                  <span className="log-time">{formatInstant(log.ts)}</span>
                  <strong className="log-level">{log.level}</strong>
                  <span className="log-message">{log.message}</span>
                </li>
              ))}
            </ol>
            <Pagination
              page={logs.page}
              totalPages={logs.totalPages}
              onPageChange={setLogsPage}
            />
          </>
        ) : null}
      </section>
    </section>
  );
}
