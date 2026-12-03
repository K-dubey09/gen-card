import { create } from 'zustand'
import type { SessionUser } from '@/lib/auth'

// Single-page app state. All views are client-side inside src/app/page.tsx.

export type View =
  | 'landing'
  | 'auth'
  | 'dashboard'
  | 'library'
  | 'new'
  | 'cardset'
  | 'roadmap'
  | 'billing'
  | 'admin'

export type AuthTab = 'signin' | 'register'

type AppState = {
  view: View
  user: SessionUser | null
  activeCardSetId: string | null
  activeRoadmapId: string | null
  activeDocumentId: string | null
  authTab: AuthTab
  setView: (view: View) => void
  setUser: (user: SessionUser | null) => void
  setActiveCardSetId: (id: string | null) => void
  setActiveRoadmapId: (id: string | null) => void
  setActiveDocumentId: (id: string | null) => void
  setAuthTab: (tab: AuthTab) => void
  updateCredits: (credits: number) => void
  reset: () => void
}

export const useAppStore = create<AppState>((set) => ({
  view: 'landing',
  user: null,
  activeCardSetId: null,
  activeRoadmapId: null,
  activeDocumentId: null,
  authTab: 'signin',
  setView: (view) => set({ view }),
  setUser: (user) => set({ user }),
  setActiveCardSetId: (activeCardSetId) => set({ activeCardSetId }),
  setActiveRoadmapId: (activeRoadmapId) => set({ activeRoadmapId }),
  setActiveDocumentId: (activeDocumentId) => set({ activeDocumentId }),
  setAuthTab: (authTab) => set({ authTab }),
  updateCredits: (credits) =>
    set((state) =>
      state.user ? { user: { ...state.user, credits } } : {}
    ),
  reset: () =>
    set({
      user: null,
      view: 'landing',
      activeCardSetId: null,
      activeRoadmapId: null,
      activeDocumentId: null,
      authTab: 'signin',
    }),
}))
