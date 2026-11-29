import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import JobDetailPage from './JobDetailPage.jsx';

vi.mock('../api.js', () => ({
  api: {
    getJob: vi.fn(),
    listRuns: vi.fn(),
    downloadRunOutput: vi.fn(),
    triggerJob: vi.fn(),
  },
  triggerBlobDownload: vi.fn(),
}));

import { api, triggerBlobDownload } from '../api.js';

function job(overrides = {}) {
  return {
    id: 'job-1',
    name: 'Daily Report',
    jobType: 'REPORT',
    scheduleKind: 'MANUAL',
    timeZone: 'UTC',
    enabled: true,
    version: 0,
    ...overrides,
  };
}

function renderPage() {
  return render(
    <MemoryRouter initialEntries={['/jobs/job-1']}>
      <Routes>
        <Route path="/jobs/:id" element={<JobDetailPage token="token-123" />} />
      </Routes>
    </MemoryRouter>,
  );
}

describe('JobDetailPage latest report link', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    api.listRuns.mockImplementation((token, id, options) => {
      if (options?.state === 'SUCCEEDED') {
        return Promise.resolve({
          content: [{ id: 'run-latest' }],
          page: 0,
          size: 1,
          totalElements: 1,
          totalPages: 1,
        });
      }
      return Promise.resolve({
        content: [],
        page: 0,
        size: 10,
        totalElements: 0,
        totalPages: 0,
      });
    });
  });

  it('downloads the latest report with the token sent via fetch and blob', async () => {
    const user = userEvent.setup();
    api.getJob.mockResolvedValue(job());
    const blob = new Blob(['job_id\n1'], { type: 'text/csv' });
    api.downloadRunOutput.mockResolvedValue({
      blob,
      filename: 'Daily-Report-run-latest.csv',
    });

    renderPage();

    const link = await screen.findByRole('link', { name: 'Latest report' });
    expect(link.getAttribute('href')).not.toContain('token');

    await user.click(link);

    await waitFor(() =>
      expect(api.downloadRunOutput).toHaveBeenCalledWith('token-123', 'run-latest'),
    );
    await waitFor(() =>
      expect(triggerBlobDownload).toHaveBeenCalledWith(
        blob,
        'Daily-Report-run-latest.csv',
      ),
    );
  });

  it('does not show the latest report link for non-REPORT jobs', async () => {
    api.getJob.mockResolvedValue(job({ jobType: 'HTTP' }));

    renderPage();

    expect(await screen.findByRole('heading', { name: 'Daily Report' })).toBeInTheDocument();
    expect(screen.queryByRole('link', { name: 'Latest report' })).not.toBeInTheDocument();
  });
});
