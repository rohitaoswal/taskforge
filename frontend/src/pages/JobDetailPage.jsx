import { useCallback, useEffect, useState } from 'react';
import { Link, useParams } from 'react-router-dom';
import { api, triggerBlobDownload } from '../api.js';
import ErrorBox from '../components/ErrorBox.jsx';
import Pagination from '../components/Pagination.jsx';
import RunsTable from '../components/RunsTable.jsx';
import StatusBadge from '../components/StatusBadge.jsx';
import { formatInstant } from '../format.js';

const RUN_STATES = ['', 'PENDING', 'RUNNING', 'SUCCEEDED', 'RETRY_WAIT', 'DEAD'];

export default function JobDetailPage({ token }) {
  const { id } = useParams();
  const [job, setJob] = useState(null);
  const [deletedJob, setDeletedJob] = useState(false);
  const [jobLoading, setJobLoading] = useState(true);
  const [jobError, setJobError] = useState(null);
  const [runsData, setRunsData] = useState(null);
  const [runsLoading, setRunsLoading] = useState(true);
  const [runsError, setRunsError] = useState(null);
  const [page, setPage] = useState(0);
  const [stateFilter, setStateFilter] = useState('');
  const [actionError, setActionError] = useState(null);
  const [actionMessage, setActionMessage] = useState('');
  const [triggering, setTriggering] = useState(false);
  const [latestReportRunId, setLatestReportRunId] = useState(null);
  const [reportDownloading, setReportDownloading] = useState(false);
  const [reportError, setReportError] = useState(null);

  useEffect(() => {
    let active = true;
    setJobLoading(true);
    setJobError(null);
    setDeletedJob(false);
    api
      .getJob(token, id)
      .then((result) => {
        if (active) {
          setJob(result);
        }
      })
      .catch((error) => {
        if (!active) {
          return;
        }
        if (error.status === 404) {
          setJob(null);
          setDeletedJob(true);
        } else {
          setJobError(error);
        }
      })
      .finally(() => {
        if (active) {
          setJobLoading(false);
        }
      });
    return () => {
      active = false;
    };
  }, [id, token]);

  const loadRuns = useCallback(async () => {
    setRunsLoading(true);
    setRunsError(null);
    try {
      setRunsData(await api.listRuns(token, id, { page, size: 10, state: stateFilter }));
    } catch (error) {
      setRunsError(error);
    } finally {
      setRunsLoading(false);
    }
  }, [id, page, stateFilter, token]);

  useEffect(() => {
    loadRuns();
  }, [loadRuns]);

  useEffect(() => {
    let active = true;
    if (!job || job.jobType !== 'REPORT') {
      setLatestReportRunId(null);
      return () => {
        active = false;
      };
    }
    api
      .listRuns(token, id, { page: 0, size: 1, state: 'SUCCEEDED' })
      .then((result) => {
        if (active) {
          setLatestReportRunId(result.content?.[0]?.id ?? null);
        }
      })
      .catch(() => {
        if (active) {
          setLatestReportRunId(null);
        }
      });
    return () => {
      active = false;
    };
  }, [job, runsData, id, token]);

  async function handleLatestReport() {
    if (!latestReportRunId) {
      return;
    }
    setReportDownloading(true);
    setReportError(null);
    try {
      const { blob, filename } = await api.downloadRunOutput(token, latestReportRunId);
      triggerBlobDownload(blob, filename);
    } catch (error) {
      setReportError(error);
    } finally {
      setReportDownloading(false);
    }
  }

  async function handleTrigger() {
    setTriggering(true);
    setActionError(null);
    setActionMessage('');
    try {
      const run = await api.triggerJob(token, id);
      setActionMessage(`Run ${run.id} queued.`);
      if (stateFilter) {
        setStateFilter('');
        setPage(0);
      } else if (page !== 0) {
        setPage(0);
      } else {
        await loadRuns();
      }
    } catch (error) {
      setActionError(error);
    } finally {
      setTriggering(false);
    }
  }

  const title = job?.name || (deletedJob ? 'Deleted job history' : 'Job');

  return (
    <section>
      <div className="page-heading">
        <div>
          <h1>{title}</h1>
          <p className="muted">Run history stays available after editing or deletion.</p>
        </div>
        {job && (
          <div className="heading-actions">
            {job.jobType === 'REPORT' && latestReportRunId && (
              <a
                className="button-link secondary"
                href={`/api/runs/${latestReportRunId}/output`}
                onClick={(event) => {
                  event.preventDefault();
                  handleLatestReport();
                }}
              >
                {reportDownloading ? 'Downloading…' : 'Latest report'}
              </a>
            )}
            <Link className="button-link secondary" to={`/jobs/${job.id}/edit`}>
              Edit job
            </Link>
            <button
              type="button"
              onClick={handleTrigger}
              disabled={!job.enabled || triggering}
              title={!job.enabled ? 'Enable the job before triggering it' : undefined}
            >
              {triggering ? 'Triggering…' : 'Trigger now'}
            </button>
          </div>
        )}
      </div>

      <ErrorBox error={jobError || actionError || reportError} />
      {actionMessage && (
        <div className="success-box" role="status">
          {actionMessage}
        </div>
      )}

      {jobLoading ? (
        <p className="loading">Loading job…</p>
      ) : deletedJob ? (
        <div className="notice-box">
          This job was deleted. Its execution history remains visible below.
        </div>
      ) : job ? (
        <div className="summary-card">
          <div>
            <span className="label">Status</span>
            <StatusBadge status={job.enabled ? 'ENABLED' : 'DISABLED'} />
          </div>
          <div>
            <span className="label">Type</span>
            <strong>{job.jobType}</strong>
          </div>
          <div>
            <span className="label">Schedule</span>
            <strong>{job.scheduleKind}</strong>
          </div>
          <div>
            <span className="label">Time zone</span>
            <strong>{job.timeZone}</strong>
          </div>
          <div>
            <span className="label">Next run</span>
            <strong>{formatInstant(job.nextRunAt)}</strong>
          </div>
          <div>
            <span className="label">Version</span>
            <strong>{job.version}</strong>
          </div>
        </div>
      ) : null}

      <div className="section-heading">
        <h2>Run history</h2>
        <div className="section-controls">
          <div className="field inline-field">
            <label htmlFor="run-state-filter">Run state</label>
            <select
              id="run-state-filter"
              value={stateFilter}
              onChange={(event) => {
                setStateFilter(event.target.value);
                setPage(0);
              }}
            >
              {RUN_STATES.map((state) => (
                <option key={state || 'ALL'} value={state}>
                  {state || 'All states'}
                </option>
              ))}
            </select>
          </div>
          <button
            type="button"
            className="secondary"
            onClick={loadRuns}
            disabled={runsLoading}
          >
            Refresh runs
          </button>
        </div>
      </div>

      <ErrorBox error={runsError} />
      {runsLoading && !runsData ? (
        <p className="loading">Loading runs…</p>
      ) : runsData ? (
        <>
          <RunsTable runs={runsData.content} />
          <Pagination
            page={runsData.page}
            totalPages={runsData.totalPages}
            onPageChange={setPage}
          />
        </>
      ) : null}
    </section>
  );
}
