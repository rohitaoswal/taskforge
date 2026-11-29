import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import RunDetailPage from './RunDetailPage.jsx';

vi.mock('../api.js', () => ({
  api: {
    getRun: vi.fn(),
    listLogs: vi.fn(),
    downloadRunOutput: vi.fn(),
  },
  triggerBlobDownload: vi.fn(),
}));

import { api, triggerBlobDownload } from '../api.js';

function runDetail(overrides = {}) {
  return {
    id: 'run-1',
    jobId: 'job-1',
    triggerKind: 'MANUAL',
    state: 'SUCCEEDED',
    attemptCount: 1,
    maxAttempts: 3,
    startedAt: '2026-12-26T10:00:00Z',
    finishedAt: '2026-12-26T10:00:05Z',
    createdAt: '2026-12-26T10:00:00Z',
    resultSummary: 'REPORT jobs-summary generated',
    resultOutputPreview: '<img src=x onerror="window.pwned=true">job_id,name\n1,hello',
    resultOutputAvailable: true,
    errorMessage: null,
    attempts: [],
    ...overrides,
  };
}

function renderPage() {
  return render(
    <MemoryRouter initialEntries={['/runs/run-1']}>
      <Routes>
        <Route path="/runs/:id" element={<RunDetailPage token="token-123" />} />
      </Routes>
    </MemoryRouter>,
  );
}

describe('RunDetailPage output preview and download', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    api.listLogs.mockResolvedValue({
      content: [],
      page: 0,
      size: 50,
      totalElements: 0,
      totalPages: 0,
    });
    window.pwned = false;
  });

  it('shows the summary and preview as plain text and downloads via fetch and blob', async () => {
    const user = userEvent.setup();
    api.getRun.mockResolvedValue(runDetail());
    const blob = new Blob(['job_id,name\n1,hello'], { type: 'text/csv' });
    api.downloadRunOutput.mockResolvedValue({ blob, filename: 'Report-run-1.csv' });

    const { container } = renderPage();

    expect(await screen.findByText('REPORT jobs-summary generated')).toBeInTheDocument();
    expect(
      screen.getByRole('heading', { name: 'Result output preview' }),
    ).toBeInTheDocument();
    const preview = container.querySelector('.output-preview');
    expect(preview.textContent).toContain('<img src=x onerror="window.pwned=true">');
    expect(container.querySelector('.output-preview img')).toBeNull();
    expect(window.pwned).toBe(false);

    await user.click(screen.getByRole('button', { name: 'Download CSV' }));
    await waitFor(() =>
      expect(api.downloadRunOutput).toHaveBeenCalledWith('token-123', 'run-1'),
    );
    await waitFor(() =>
      expect(triggerBlobDownload).toHaveBeenCalledWith(blob, 'Report-run-1.csv'),
    );
  });

  it('hides the preview and download button when the run has no output', async () => {
    api.getRun.mockResolvedValue(
      runDetail({ resultOutputPreview: null, resultOutputAvailable: false }),
    );

    renderPage();

    expect(await screen.findByText('REPORT jobs-summary generated')).toBeInTheDocument();
    expect(
      screen.queryByRole('button', { name: 'Download CSV' }),
    ).not.toBeInTheDocument();
    expect(screen.queryByRole('heading', { name: 'Result output preview' })).not.toBeInTheDocument();
  });
});
