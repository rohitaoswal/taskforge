import { useCallback, useEffect, useState } from 'react';
import { Link } from 'react-router-dom';
import { api } from '../api.js';
import ErrorBox from '../components/ErrorBox.jsx';
import Pagination from '../components/Pagination.jsx';
import StatusBadge from '../components/StatusBadge.jsx';
import { formatInstant } from '../format.js';

export default function JobsPage({ token }) {
  const [page, setPage] = useState(0);
  const [data, setData] = useState(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState(null);
  const [actionError, setActionError] = useState(null);
  const [actionMessage, setActionMessage] = useState('');
  const [busyId, setBusyId] = useState('');

  const load = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      setData(await api.listJobs(token, page, 10));
    } catch (requestError) {
      setError(requestError);
    } finally {
      setLoading(false);
    }
  }, [token, page]);

  useEffect(() => {
    load();
  }, [load]);

  async function runAction(jobId, action, message) {
    setBusyId(jobId);
    setActionError(null);
    setActionMessage('');
    try {
      const result = await action();
      setActionMessage(typeof message === 'function' ? message(result) : message);
      await load();
    } catch (requestError) {
      setActionError(requestError);
    } finally {
      setBusyId('');
    }
  }

  async function deleteJob(job) {
    if (!window.confirm(`Delete "${job.name}"? Its run history will remain available.`)) {
      return;
    }
    setBusyId(job.id);
    setActionError(null);
    setActionMessage('');
    try {
      await api.deleteJob(token, job.id);
      if (data && data.content.length === 1 && page > 0) {
        setPage(page - 1);
      } else {
        await load();
      }
    } catch (requestError) {
      setActionError(requestError);
    } finally {
      setBusyId('');
    }
  }

  return (
    <section>
      <div className="page-heading">
        <div>
          <h1>Jobs</h1>
          <p className="muted">Create, trigger and monitor scheduled work.</p>
        </div>
        <Link className="button-link" to="/jobs/new">
          New job
        </Link>
      </div>

      <ErrorBox error={error || actionError} />
      {actionMessage && (
        <div className="success-box" role="status">
          {actionMessage}
        </div>
      )}

      {loading && !data ? (
        <p className="loading">Loading jobs…</p>
      ) : data && data.content.length === 0 ? (
        <p className="empty-state">No jobs yet. Create your first job to get started.</p>
      ) : data ? (
        <>
          <div className="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>Name</th>
                  <th>Type</th>
                  <th>Schedule</th>
                  <th>Status</th>
                  <th>Next run</th>
                  <th>Actions</th>
                </tr>
              </thead>
              <tbody>
                {data.content.map((job) => {
                  const busy = busyId === job.id;
                  return (
                    <tr key={job.id}>
                      <td>
                        <Link to={`/jobs/${job.id}`}>{job.name}</Link>
                      </td>
                      <td>{job.jobType}</td>
                      <td>{job.scheduleKind}</td>
                      <td>
                        <StatusBadge status={job.enabled ? 'ENABLED' : 'DISABLED'} />
                      </td>
                      <td>{formatInstant(job.nextRunAt)}</td>
                      <td className="actions">
                        <Link to={`/jobs/${job.id}/edit`}>Edit</Link>
                        {job.enabled ? (
                          <button
                            type="button"
                            className="small secondary"
                            disabled={busy}
                            onClick={() =>
                              runAction(
                                job.id,
                                () => api.disableJob(token, job.id),
                                `Disabled ${job.name}.`,
                              )
                            }
                          >
                            Disable
                          </button>
                        ) : (
                          <button
                            type="button"
                            className="small secondary"
                            disabled={busy}
                            onClick={() =>
                              runAction(
                                job.id,
                                () => api.enableJob(token, job.id),
                                `Enabled ${job.name}.`,
                              )
                            }
                          >
                            Enable
                          </button>
                        )}
                        <button
                          type="button"
                          className="small"
                          disabled={busy || !job.enabled}
                          title={!job.enabled ? 'Enable the job before triggering it' : undefined}
                          onClick={() =>
                            runAction(
                              job.id,
                              () => api.triggerJob(token, job.id),
                              (run) => `Run ${run.id} queued.`,
                            )
                          }
                        >
                          Trigger
                        </button>
                        <button
                          type="button"
                          className="small danger"
                          disabled={busy}
                          onClick={() => deleteJob(job)}
                        >
                          Delete
                        </button>
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
          <Pagination page={data.page} totalPages={data.totalPages} onPageChange={setPage} />
        </>
      ) : null}
    </section>
  );
}
