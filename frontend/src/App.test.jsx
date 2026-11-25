import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import App from './App.jsx';

vi.mock('./api.js', () => ({
  api: {
    login: vi.fn(),
    register: vi.fn(),
    listJobs: vi.fn(),
    listWorkers: vi.fn(),
    getJob: vi.fn(),
    listRuns: vi.fn(),
    getRun: vi.fn(),
    listLogs: vi.fn(),
    createDiagnosis: vi.fn(),
  },
  setUnauthorizedHandler: vi.fn(),
}));

import { api } from './api.js';

describe('login flow', () => {
  beforeEach(() => {
    sessionStorage.clear();
    vi.clearAllMocks();
    api.listJobs.mockResolvedValue({
      content: [],
      page: 0,
      size: 10,
      totalElements: 0,
      totalPages: 0,
    });
  });

  it('logs in, stores the token, shows jobs, and logs out cleanly', async () => {
    const user = userEvent.setup();
    api.login.mockResolvedValue({
      token: 'token-123',
      user: { id: 'user-1', email: 'alice@example.com', role: 'USER' },
    });

    render(
      <MemoryRouter initialEntries={['/login']}>
        <App />
      </MemoryRouter>,
    );

    await user.type(screen.getByLabelText('Email'), 'alice@example.com');
    await user.type(screen.getByLabelText('Password'), 'CorrectHorse1');
    await user.click(screen.getByRole('button', { name: 'Log in' }));

    expect(await screen.findByRole('heading', { name: 'Jobs' })).toBeInTheDocument();
    expect(sessionStorage.getItem('taskforge_token')).toBe('token-123');
    expect(screen.getByText('alice@example.com')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Log out' }));
    expect(await screen.findByRole('heading', { name: 'Log in to TaskForge' })).toBeInTheDocument();
    expect(sessionStorage.getItem('taskforge_token')).toBeNull();
  });
});
