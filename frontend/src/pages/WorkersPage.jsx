import { useCallback, useEffect, useState } from 'react';
import { api } from '../api.js';
import ErrorBox from '../components/ErrorBox.jsx';
import Pagination from '../components/Pagination.jsx';
import StatusBadge from '../components/StatusBadge.jsx';
import { formatInstant, shortId } from '../format.js';

export default function WorkersPage({ token }) {
  const [page, setPage] = useState(0);
  const [data, setData] = useState(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState(null);

  const load = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      setData(await api.listWorkers(token, page, 20));
    } catch (requestError) {
      setError(requestError);
    } finally {
      setLoading(false);
    }
  }, [token, page]);

  useEffect(() => {
    load();
  }, [load]);

  return (
    <section>
      <div className="page-heading">
        <div>
          <h1>Workers</h1>
          <p className="muted">Live, stale and stopped worker processes.</p>
        </div>
        <button type="button" className="secondary" onClick={load} disabled={loading}>
          Refresh
        </button>
      </div>
      <ErrorBox error={error} />
      {loading && !data ? (
        <p className="loading">Loading workers…</p>
      ) : data && data.content.length === 0 ? (
        <p className="empty-state">No workers have registered yet.</p>
      ) : data ? (
        <>
          <div className="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>Worker</th>
                  <th>Host</th>
                  <th>Status</th>
                  <th>Last heartbeat</th>
                  <th>Stopped</th>
                  <th>Active runs</th>
                  <th>Version</th>
                </tr>
              </thead>
              <tbody>
                {data.content.map((worker) => (
                  <tr key={worker.id}>
                    <td title={worker.id}>{shortId(worker.id)}</td>
                    <td>
                      {worker.hostname}:{worker.pid}
                    </td>
                    <td>
                      <StatusBadge status={worker.status} />
                    </td>
                    <td>{formatInstant(worker.lastHeartbeatAt)}</td>
                    <td>{formatInstant(worker.stoppedAt)}</td>
                    <td>{worker.currentRunCount}</td>
                    <td>{worker.version}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <Pagination page={data.page} totalPages={data.totalPages} onPageChange={setPage} />
        </>
      ) : null}
    </section>
  );
}
