import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it, vi } from 'vitest';
import JobForm from './JobForm.jsx';

const editJob = {
  id: 'job-1',
  name: 'Secret webhook',
  jobType: 'HTTP',
  params: {
    url: 'https://api.example.com/hook',
    method: 'POST',
    headers: { Authorization: '[REDACTED]', 'Content-Type': 'application/json' },
  },
  scheduleKind: 'MANUAL',
  timeZone: 'UTC',
  maxAttempts: 3,
  retryBackoffSeconds: 60,
  timeoutSeconds: 30,
  version: 4,
};

describe('JobForm', () => {
  it('shows client validation errors and does not submit an empty form', async () => {
    const user = userEvent.setup();
    const onSubmit = vi.fn();
    render(<JobForm mode="create" onSubmit={onSubmit} onCancel={() => {}} />);

    await user.click(screen.getByRole('button', { name: 'Create job' }));

    expect(screen.getByText('Name is required.')).toBeInTheDocument();
    expect(screen.getByText('URL is required.')).toBeInTheDocument();
    expect(onSubmit).not.toHaveBeenCalled();
  });

  it('switches the visible fields for HTTP, EMAIL and REPORT', async () => {
    const user = userEvent.setup();
    render(<JobForm mode="create" onSubmit={() => {}} onCancel={() => {}} />);

    expect(screen.getByLabelText('URL')).toBeInTheDocument();
    expect(screen.queryByLabelText('Recipients')).not.toBeInTheDocument();

    await user.selectOptions(screen.getByLabelText('Job type'), 'EMAIL');
    expect(screen.getByLabelText('Recipients')).toBeInTheDocument();
    expect(screen.getByLabelText('Subject')).toBeInTheDocument();
    expect(screen.getByLabelText('Email body')).toBeInTheDocument();
    expect(screen.queryByLabelText('URL')).not.toBeInTheDocument();

    await user.selectOptions(screen.getByLabelText('Job type'), 'REPORT');
    expect(screen.getByLabelText('Report')).toBeInTheDocument();
    expect(screen.queryByLabelText('Subject')).not.toBeInTheDocument();
  });

  it('keeps a redacted secret placeholder when an unrelated field is edited', async () => {
    const user = userEvent.setup();
    const onSubmit = vi.fn();
    render(
      <JobForm
        mode="edit"
        initialJob={editJob}
        onSubmit={onSubmit}
        onCancel={() => {}}
      />,
    );

    expect(screen.getByLabelText('Headers (JSON)').value).toContain('[REDACTED]');
    await user.clear(screen.getByLabelText('Name'));
    await user.type(screen.getByLabelText('Name'), 'Renamed webhook');
    await user.click(screen.getByRole('button', { name: 'Save changes' }));

    expect(onSubmit).toHaveBeenCalledTimes(1);
    const payload = onSubmit.mock.calls[0][0];
    expect(payload.name).toBe('Renamed webhook');
    expect(payload.version).toBe(4);
    expect(payload.params.headers.Authorization).toBe('[REDACTED]');
  });

  it('renders backend field errors beside the matching field', () => {
    render(
      <JobForm
        mode="create"
        serverError={{
          message: 'Job configuration validation failed',
          fieldErrors: { 'params.url': 'Host is not allowed' },
        }}
        onSubmit={() => {}}
        onCancel={() => {}}
      />,
    );

    expect(screen.getByText('Host is not allowed')).toBeInTheDocument();
  });
});
