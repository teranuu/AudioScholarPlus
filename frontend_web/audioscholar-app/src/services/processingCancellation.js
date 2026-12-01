import { API_BASE_URL } from './authService';

export async function cancelProcessing({ kind, id, uploadKey }) {
  const resource = uploadKey ? `uploads/${kind}/${encodeURIComponent(uploadKey)}` : `processes/${kind}/${encodeURIComponent(id)}`;
  const response = await fetch(`${API_BASE_URL}api/audio/${resource}`, {
    method: 'DELETE',
    headers: { Authorization: `Bearer ${localStorage.getItem('AuthToken')}`, 'X-AudioScholar-Client': 'WEB' },
  });
  if (!response.ok) {
    let message = 'Could not cancel and delete this process. Please try again.';
    try { message = (await response.json()).message || message; } catch { /* Keep the fallback for non-JSON errors. */ }
    throw new Error(message);
  }
  return response.status === 204 ? null : response.json();
}
