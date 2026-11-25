const TOKEN_KEY = 'taskforge_token';
const USER_KEY = 'taskforge_user';

// sessionStorage keeps the JWT for this browser tab and clears it when the tab closes.
export function loadSession() {
  const token = sessionStorage.getItem(TOKEN_KEY);
  if (!token) {
    return { token: '', user: null };
  }
  try {
    const user = JSON.parse(sessionStorage.getItem(USER_KEY) || 'null');
    return { token, user };
  } catch {
    return { token, user: null };
  }
}

export function saveSession(token, user) {
  sessionStorage.setItem(TOKEN_KEY, token);
  sessionStorage.setItem(USER_KEY, JSON.stringify(user));
}

export function clearSession() {
  sessionStorage.removeItem(TOKEN_KEY);
  sessionStorage.removeItem(USER_KEY);
}
