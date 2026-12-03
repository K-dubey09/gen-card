// Fetch helper for the CardMaker SPA.
// Always relative paths (gateway-friendly) + cookies for session auth.

export class ApiClientError extends Error {
  status: number
  constructor(status: number, message: string) {
    super(message)
    this.name = 'ApiClientError'
    this.status = status
  }
}

export async function api<T>(path: string, init?: RequestInit): Promise<T> {
  const isForm = init?.body instanceof FormData
  const res = await fetch(path, {
    ...init,
    credentials: 'include',
    headers: isForm
      ? init?.headers
      : { 'Content-Type': 'application/json', ...init?.headers },
  })

  const data: unknown = await res.json().catch(() => null)
  if (!res.ok) {
    const message =
      data &&
      typeof data === 'object' &&
      'error' in data &&
      typeof (data as { error: unknown }).error === 'string'
        ? (data as { error: string }).error
        : `Request failed (${res.status})`
    throw new ApiClientError(res.status, message)
  }
  return data as T
}
