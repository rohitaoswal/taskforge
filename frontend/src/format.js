export function formatInstant(value) {
  if (!value) {
    return '—';
  }
  return new Date(value).toISOString().replace('T', ' ').replace('Z', ' UTC');
}

export function shortId(value) {
  return value ? value.slice(0, 8) : '—';
}
