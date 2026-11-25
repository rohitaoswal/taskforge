import { render, screen } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { describe, expect, it } from 'vitest';
import RunsTable from './RunsTable.jsx';

describe('RunsTable', () => {
  it('renders newest-first rows supplied by the API with state badges and detail links', () => {
    const runs = [
      {
        id: 'run-newest-1234',
        state: 'DEAD',
        triggerKind: 'MANUAL',
        attemptCount: 3,
        maxAttempts: 3,
        scheduledFor: '2026-12-24T10:00:00Z',
        finishedAt: '2026-12-24T10:01:00Z',
      },
      {
        id: 'run-older-5678',
        state: 'SUCCEEDED',
        triggerKind: 'SCHEDULED',
        attemptCount: 1,
        maxAttempts: 3,
        scheduledFor: '2026-12-23T10:00:00Z',
        finishedAt: '2026-12-23T10:00:05Z',
      },
    ];

    render(
      <MemoryRouter>
        <RunsTable runs={runs} />
      </MemoryRouter>,
    );

    const rows = screen.getAllByRole('row');
    expect(rows).toHaveLength(3);
    expect(rows[1]).toHaveTextContent('DEAD');
    expect(rows[2]).toHaveTextContent('SUCCEEDED');
    expect(screen.getAllByRole('link', { name: 'View run' })[0]).toHaveAttribute(
      'href',
      '/runs/run-newest-1234',
    );
  });

  it('shows an empty state when there are no runs', () => {
    render(<RunsTable runs={[]} />);
    expect(screen.getByText('No runs match this view.')).toBeInTheDocument();
  });
});
