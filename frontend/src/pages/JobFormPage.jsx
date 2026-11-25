import { useEffect, useState } from 'react';
import { useNavigate, useParams } from 'react-router-dom';
import { api } from '../api.js';
import ErrorBox from '../components/ErrorBox.jsx';
import JobForm from '../components/JobForm.jsx';

export default function JobFormPage({ token }) {
  const { id } = useParams();
  const navigate = useNavigate();
  const editing = Boolean(id);
  const [job, setJob] = useState(null);
  const [loading, setLoading] = useState(editing);
  const [loadError, setLoadError] = useState(null);
  const [saving, setSaving] = useState(false);
  const [serverError, setServerError] = useState(null);

  useEffect(() => {
    if (!editing) {
      return undefined;
    }
    let active = true;
    setLoading(true);
    setLoadError(null);
    api
      .getJob(token, id)
      .then((result) => {
        if (active) {
          setJob(result);
        }
      })
      .catch((error) => {
        if (active) {
          setLoadError(error);
        }
      })
      .finally(() => {
        if (active) {
          setLoading(false);
        }
      });
    return () => {
      active = false;
    };
  }, [editing, id, token]);

  async function handleSubmit(payload) {
    setSaving(true);
    setServerError(null);
    try {
      if (editing) {
        await api.updateJob(token, id, payload);
        navigate(`/jobs/${id}`);
      } else {
        const created = await api.createJob(token, payload);
        navigate(`/jobs/${created.id}`);
      }
    } catch (error) {
      if (error.code === 'CONCURRENT_UPDATE') {
        setServerError({
          message:
            'This job was changed by someone else. Reload the job before saving again.',
          fieldErrors: {},
        });
      } else {
        setServerError(error);
      }
    } finally {
      setSaving(false);
    }
  }

  async function handlePreview(cronExpression, timeZone) {
    return api.previewSchedule(token, cronExpression, timeZone, 5);
  }

  function handleCancel() {
    navigate(editing ? `/jobs/${id}` : '/jobs');
  }

  return (
    <section>
      <div className="page-heading">
        <div>
          <h1>{editing ? 'Edit job' : 'Create job'}</h1>
          <p className="muted">
            {editing
              ? 'Changes use optimistic locking to protect concurrent edits.'
              : 'Choose a job type and schedule. No code or scripts are uploaded.'}
          </p>
        </div>
      </div>
      {loading ? (
        <p className="loading">Loading job…</p>
      ) : loadError ? (
        <ErrorBox error={loadError} />
      ) : (
        <>
          <ErrorBox error={serverError} />
          <JobForm
            key={job?.id || 'new'}
            initialJob={job}
            mode={editing ? 'edit' : 'create'}
            saving={saving}
            serverError={serverError}
            onSubmit={handleSubmit}
            onPreview={handlePreview}
            onCancel={handleCancel}
          />
        </>
      )}
    </section>
  );
}
