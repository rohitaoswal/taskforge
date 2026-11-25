import { useEffect, useState } from 'react';
import { Navigate, Route, Routes, useNavigate } from 'react-router-dom';
import { setUnauthorizedHandler } from './api.js';
import { clearSession, loadSession, saveSession } from './auth.js';
import Layout from './components/Layout.jsx';
import JobDetailPage from './pages/JobDetailPage.jsx';
import JobFormPage from './pages/JobFormPage.jsx';
import JobsPage from './pages/JobsPage.jsx';
import LoginPage from './pages/LoginPage.jsx';
import RegisterPage from './pages/RegisterPage.jsx';
import RunDetailPage from './pages/RunDetailPage.jsx';
import WorkersPage from './pages/WorkersPage.jsx';

export default function App() {
  const navigate = useNavigate();
  const [session, setSession] = useState(loadSession);

  useEffect(() => {
    setUnauthorizedHandler(() => {
      clearSession();
      setSession({ token: '', user: null });
      navigate('/login', { replace: true });
    });
    return () => setUnauthorizedHandler(null);
  }, [navigate]);

  function handleLogin(token, user) {
    saveSession(token, user);
    setSession({ token, user });
    navigate('/jobs', { replace: true });
  }

  function handleLogout() {
    clearSession();
    setSession({ token: '', user: null });
    navigate('/login', { replace: true });
  }

  return (
    <Routes>
      <Route
        path="/login"
        element={
          session.token ? <Navigate to="/jobs" replace /> : <LoginPage onLogin={handleLogin} />
        }
      />
      <Route
        path="/register"
        element={
          session.token ? <Navigate to="/jobs" replace /> : <RegisterPage onLogin={handleLogin} />
        }
      />
      <Route
        element={
          session.token ? (
            <Layout user={session.user} onLogout={handleLogout} />
          ) : (
            <Navigate to="/login" replace />
          )
        }
      >
        <Route path="/" element={<Navigate to="/jobs" replace />} />
        <Route path="/jobs" element={<JobsPage token={session.token} />} />
        <Route path="/jobs/new" element={<JobFormPage token={session.token} />} />
        <Route path="/jobs/:id/edit" element={<JobFormPage token={session.token} />} />
        <Route path="/jobs/:id" element={<JobDetailPage token={session.token} />} />
        <Route path="/runs/:id" element={<RunDetailPage token={session.token} />} />
        <Route path="/workers" element={<WorkersPage token={session.token} />} />
      </Route>
      <Route
        path="*"
        element={<Navigate to={session.token ? '/jobs' : '/login'} replace />}
      />
    </Routes>
  );
}
