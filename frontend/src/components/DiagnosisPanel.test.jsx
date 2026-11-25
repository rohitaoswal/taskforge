import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it, vi } from 'vitest';
import DiagnosisPanel from './DiagnosisPanel.jsx';

describe('DiagnosisPanel', () => {
  it('shows loading and then renders diagnosis output as plain text', async () => {
    const user = userEvent.setup();
    let resolveDiagnosis;
    const onDiagnose = vi.fn(
      () =>
        new Promise((resolve) => {
          resolveDiagnosis = resolve;
        }),
    );
    const unsafeText = '<img src=x onerror="window.diagnosisPwned=true">Likely cause: HTTP 500';
    window.diagnosisPwned = false;

    const { container } = render(<DiagnosisPanel onDiagnose={onDiagnose} />);
    await user.click(screen.getByRole('button', { name: 'Explain failure' }));

    expect(screen.getByRole('button', { name: 'Explaining…' })).toBeDisabled();
    resolveDiagnosis({ status: 'SUCCEEDED', diagnosisText: unsafeText });

    expect(await screen.findByText(unsafeText)).toBeInTheDocument();
    expect(container.querySelector('.diagnosis-text img')).toBeNull();
    expect(window.diagnosisPwned).toBe(false);
  });

  it('shows a clear not-enabled state when the API feature flag is off', async () => {
    const user = userEvent.setup();
    const onDiagnose = vi
      .fn()
      .mockRejectedValue({ code: 'AI_DIAGNOSIS_DISABLED', status: 503 });
    render(<DiagnosisPanel onDiagnose={onDiagnose} />);

    await user.click(screen.getByRole('button', { name: 'Explain failure' }));
    expect(
      await screen.findByText('AI diagnosis is not enabled for this TaskForge instance.'),
    ).toBeInTheDocument();
  });

  it('handles timeout and model failure states cleanly', async () => {
    const user = userEvent.setup();
    const onDiagnose = vi
      .fn()
      .mockRejectedValueOnce({ code: 'REQUEST_TIMEOUT', status: 0 })
      .mockRejectedValueOnce({ code: 'DIAGNOSIS_FAILED', message: 'The model failed.' });
    render(<DiagnosisPanel onDiagnose={onDiagnose} />);

    await user.click(screen.getByRole('button', { name: 'Explain failure' }));
    expect(
      await screen.findByText('The diagnosis request timed out. You can try again later.'),
    ).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Explain failure' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('The model failed.');
  });
});
