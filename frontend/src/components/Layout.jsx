import { Link, NavLink, Outlet } from 'react-router-dom';

export default function Layout({ user, onLogout }) {
  return (
    <div className="app-shell">
      <header className="topbar">
        <Link to="/jobs" className="brand">
          TaskForge
        </Link>
        <nav className="main-nav" aria-label="Main navigation">
          <NavLink to="/jobs" end>
            Jobs
          </NavLink>
          <NavLink to="/jobs/new">New job</NavLink>
          <NavLink to="/workers">Workers</NavLink>
        </nav>
        <div className="session-area">
          {user?.email && <span className="session-email">{user.email}</span>}
          <button type="button" className="secondary" onClick={onLogout}>
            Log out
          </button>
        </div>
      </header>
      <main className="content">
        <Outlet />
      </main>
    </div>
  );
}
