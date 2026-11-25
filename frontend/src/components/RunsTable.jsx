import { Link } from 'react-router-dom';
import { formatInstant, shortId } from '../format.js';
import StatusBadge from './StatusBadge.jsx';

export default function RunsTable({ runs }) {
  if (!runs || runs.length === 0) {
    return <p className="empty-state">No runs match this view.</p>;
  }
  return (
    <div className="table-wrap">
      <table>
        <thead>
          <tr>
            <th>Run</th>
            <th>State</th>
            <th>Trigger</th>
            <th>Attempts</th>
            <th>Scheduled for</th>
            <th>Finished</th>
            <th>Action</th>
          </tr>
        </thead>
        <tbody>
          {runs.map((run) => (
            <tr key={run.id}>
              <td>{shortId(run.id)}</td>
              <td>
                <StatusBadge status={run.state} />
              </td>
              <td>{run.triggerKind}</td>
              <td>
                {run.attemptCount} / {run.maxAttempts}
              </td>
              <td>{formatInstant(run.scheduledFor || run.createdAt)}</td>
              <td>{formatInstant(run.finishedAt)}</td>
              <td>
                <Link to={`/runs/${run.id}`}>View run</Link>
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}
