import { useState } from 'react';
import ErrorBox from './ErrorBox.jsx';

export default function DiagnosisPanel({ onDiagnose }) {
  const [phase, setPhase] = useState('idle');
  const [result, setResult] = useState(null);
  const [errorMessage, setErrorMessage] = useState('');

  async function handleDiagnose() {
    setPhase('loading');
    setResult(null);
    setErrorMessage('');
    try {
      const response = await onDiagnose();
      if (response.status === 'FAILED') {
        setErrorMessage(response.diagnosisText || 'The model could not produce a diagnosis.');
        setPhase('error');
      } else {
        setResult(response);
        setPhase('success');
      }
    } catch (error) {
      if (error.code === 'AI_DIAGNOSIS_DISABLED') {
        setPhase('not_enabled');
      } else if (
        error.code === 'REQUEST_TIMEOUT' ||
        error.code === 'DIAGNOSIS_TIMEOUT' ||
        error.status === 504
      ) {
        setPhase('timeout');
      } else {
        setErrorMessage(error.message || 'The diagnosis request failed.');
        setPhase('error');
      }
    }
  }

  return (
    <section className="diagnosis-panel" aria-live="polite">
      <button type="button" onClick={handleDiagnose} disabled={phase === 'loading'}>
        {phase === 'loading' ? 'Explaining…' : 'Explain failure'}
      </button>
      {phase === 'loading' && <p>Contacting the diagnosis model…</p>}
      {phase === 'not_enabled' && (
        <p className="notice">AI diagnosis is not enabled for this TaskForge instance.</p>
      )}
      {phase === 'timeout' && (
        <p className="notice">
          The diagnosis request timed out. You can try again later.
        </p>
      )}
      {phase === 'error' && <ErrorBox error={errorMessage} />}
      {phase === 'success' && result && (
        <div className="diagnosis-result">
          <h3>Diagnosis</h3>
          {/* Rendered as text on purpose: model output is never treated as HTML. */}
          <pre className="diagnosis-text">{result.diagnosisText}</pre>
        </div>
      )}
    </section>
  );
}
