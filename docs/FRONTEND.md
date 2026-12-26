# Visual Memory — Frontend

> **Status: APPROVED (2026-12-26). Steps 1 and 2 of Section 6 are built; the rest is not.** This document describes the web frontend of Phase 1, step 1.11: its technology, structure and rules. Each implementation step still needs its own approval.
> It does not repeat other documents. The user experience is in [PRODUCT.md, Section 4](PRODUCT.md#4-user-experience), the API contract in [ARCHITECTURE.md, Section 11](ARCHITECTURE.md#11-rest-api-communication), and the reasons and approval in [PROCESS.md](PROCESS.md). The visual design will get a document of its own when its specification is approved.

## 1. Scope of step 1.11

| In scope | Not in scope |
|----------|--------------|
| Application shell: collapsible side navigation, dark and light theme | Search, transcript, summaries, answers, quizzes |
| Library: the list of videos, with paging | Accounts and login |
| Watch page: video details and the player | Renaming, deleting, folders, bookmarks, notes |
| Upload of one file with a title, with progress and cancel | Several uploads at once |
| Loading, empty, error and unavailable states | Thumbnails (the API has none) and durations (`null` until Phase 2) |
| Tests and a CI job | A hosted deployment |

- The interface is in English.
- The application shows only what the backend supports: no button without a function and no invented results. Until Phase 2 no video is processed, and the interface must not suggest otherwise.

## 2. Technology

Versions were checked against the npm registry on 2026-12-26. Exact versions are pinned in `package.json` and `package-lock.json`. A library is installed in the step that first uses it: shadcn/ui, TanStack Query, Axios and Playwright are not installed yet.

| Tool | Version | Used for |
|------|---------|----------|
| Node.js | 26 (LTS) | Running the tools |
| React | 19.3.1 | Components |
| TypeScript | 6.0.3 | Type checking. Not 7.x yet: typescript-eslint 8.77 supports versions below 6.1 only |
| Vite | 8.4.6 | Development server, proxy and build. It does not check types, so `tsc --noEmit` runs as a step of its own |
| Tailwind CSS | 4.3.5 | Styling. Needs Chrome 111, Safari 16.4 or Firefox 128, or newer |
| shadcn/ui on Base UI | CLI 4.24.1 | `Button`, `Input`, `Progress` and `Dialog` only. The code is copied into the project, so it is ours to maintain |
| React Router | 8.5.5 | Navigation, in declarative mode. Loading data is TanStack Query's job |
| TanStack Query | 5.108.10 | Data from the server: loading, caching, refreshing after an upload |
| `fetch` | built into the browser | Every request except the upload |
| Axios | 1.23.0 | The upload only: it reports progress and can be cancelled |
| Lucide | 1.96.0 | Icons |
| Vitest, jsdom | 5.1.2, 31.3.0 | Unit and component tests |
| React Testing Library | 16.3.3 | Finding elements in component tests by accessible role and name |
| ESLint | 10.17.0 | Linting, with typescript-eslint and the React Hooks rules |
| Playwright for Python | with pytest-playwright 0.10.0 | Browser tests, on the existing end-to-end harness |

**Considered and not used:**

| Tool | Instead |
|------|---------|
| React Dropzone | A file input and the browser's own drag events: there is one file |
| Redux or another global store | React state; context for the theme only |
| A player library | The browser's `<video controls>` |
| eslint-plugin-jsx-a11y | It does not support ESLint 10. Accessibility is checked by role and name in component tests, and with the keyboard in browser tests |

**Later, only with the feature that needs them, and each with its own approval:** Embla Carousel (search results, Phase 3; check CSS scroll snap first), Recharts (learning analytics), PDF export. Tauri is a possible desktop package, not a decision. It needs a static build without server-side rendering, which is what Vite produces here.

## 3. Structure

```
frontend/src/
├── main.tsx
├── app/             application shell, routes, theme
├── api/             one function per endpoint, response types, ApiError
├── features/
│   ├── library/     list of videos
│   ├── upload/      upload form and its progress
│   └── watch/       video details and player
├── components/ui/   shadcn/ui components
└── styles/          tokens.css: every color, for both themes
```

- A feature may use `api/` and `components/`. It never imports from another feature.
- Only `api/` sends requests or knows a URL, and only its upload function imports Axios. Components call hooks, and hooks call functions of `api/`.
- Data from the server lives in TanStack Query only. It is not copied into component state.
- A test sits next to the file it tests.
- Colors are named by role (`background`, `primary`) in `tokens.css`. Components never contain a color value.
- Layout uses logical properties (`ms-4`, not `ml-4`), so that right-to-left support does not need a rewrite.
- Response types are written by hand: there are few of them, and the backend publishes no OpenAPI document.
- The readability rules of [AGENTS.md](../AGENTS.md) apply to all of it.

## 4. Talking to the backend

- **Boundary.** The browser talks to the backend's public API only: never to the ai-service, the database or the storage directory. The frontend holds no secrets. Everything in it can be read by its user.
- **Same origin.** In development, Vite serves the application on localhost and forwards `/api` to the backend. The backend therefore needs no CORS configuration, and the browser can read `X-Request-ID`. The development server is not opened to the network. The proxy forwards to `BACKEND_URL`, by default `http://127.0.0.1:8080`.
- **Validation.** The frontend checks input to help the user. The backend's checks decide.
- **Untrusted text.** Titles, and later any text derived from a video or generated by a model, are rendered as text. `dangerouslySetInnerHTML` is not used.

### Errors

- `fetch` does not fail on an error status, and Axios does. `api/` hides this difference: with both, an error response becomes an `ApiError` with the status, the problem's `code` and the request identifier. The interface chooses its message by `code`, never by the `detail` text.
- An unknown code, a response that is not a problem document and a connection failure get a general message.
- The request identifier is shown with server errors, so that it can be found in the backend's log.
- TanStack Query repeats a failed request three times by default. A `4xx` is not repeated: the answer would be the same.

### Upload

1. The file is passed to the request as a `File`. It is never read into JavaScript memory.
2. Progress reaches 100% when the bytes were sent, **not** when the video was saved. From then until the `201`, the interface shows that the video is being saved.
3. The user can cancel until all bytes were sent. After that the video may already be saved, so cancelling is not offered.
4. After `UPLOAD_OUTCOME_UNKNOWN`, or a connection lost after the bytes were sent, the user is asked to check the library before trying again.
5. An upload is never repeated automatically, and it has no time limit: a large file can take long.

**Known gap: the size limit.** The limit (`VIDEO_MAX_UPLOAD_SIZE`, 1 GB by default) is not available through the API. A file far over it can end in a closed connection instead of a `413` (ARCHITECTURE 11.5), which looks like any lost connection. A small read-only endpoint for the limit was approved in principle as a separate backend change. Until it exists, the message for a lost connection mentions file size as a possible cause.

### Paging

The end of the list is the smaller of `totalPages` and the offset limit of 10,000 videos (ARCHITECTURE 11.6). The API cannot search or sort, so the interface offers neither: filtering only the visible page would mislead.

### When something is missing

Every screen is designed together with what it shows when its data is not there. The full design (courses, progress, summaries, answers) stays the goal; a part of it is added when its data exists.

| Screen | Situation | What the user sees | Step |
|--------|-----------|--------------------|------|
| All | Unknown address | "Page not found" and a link to the library | 2 |
| All | The browser blocks storage, or the saved theme is not valid | Dark mode; switching still works until the page is closed | 2 |
| All | Narrow screen | The sidebar starts collapsed | 2 |
| Library | No videos yet | An explanation and a way to upload the first one | 3, upload in 5 |
| Library | Still loading; backend not reachable | Placeholders; an error with "Try again" | 3 |
| Library | No thumbnail, no duration | A background with an icon; the duration is left out, never `0:00` | 3 |
| Library | A very long title | Cut to fit, with the full title available | 3 |
| Watch | No such video | "Video not found" and a link to the library | 4 |
| Watch | The stored file is unavailable, or the browser cannot play it | An explanation in place of the player | 4 |
| Watch | Not processed yet | The video plays; its status says that it waits for processing | 4 |
| Upload | Wrong type, empty file, no title | A message before anything is sent | 5 |
| Upload | Too large, connection lost, outcome unknown | See *Upload* above | 5 |

## 5. Tests

| Level | Tool | What it checks |
|-------|------|----------------|
| Unit | Vitest | Error mapping, paging limits, title rules |
| Component | Vitest, React Testing Library | Each page's states, with the functions of `api/` replaced |
| Browser | Playwright for Python | Upload, cancel, playback, seeking and keyboard use, against the real backend jar |

Browser tests are written in Python because the end-to-end harness of `ai-service/tests/e2e` already starts the backend on a throwaway database and storage directory, and checks that they are isolated. The cost is a second language for testing the frontend.

## 6. Implementation steps

1. **Done:** project skeleton, tools and CI job. Vite's proxy was checked against the real backend jar, once, with a script that is not kept. The development server and the preview server gave the same answers as the backend itself:
   - a 400 MB upload is saved and played back byte for byte, while Vite's memory grows by about 90 to 125 MB, so the file is not held in memory;
   - `206`, `416`, `HEAD`, a playback abandoned part-way and `X-Request-ID` pass through;
   - an upload cancelled after 60 MB leaves no video, no stored file and no temporary file;
   - an upload over the limit is `413`, or a closed connection when it is far over it;
   - with the backend stopped, the proxy answers `502` with an empty body, so the interface must accept an error that is not a problem document.
2. **Done:** design tokens, dark and light theme, application shell. The sidebar lists only pages that exist: the upload entry comes with step 5.
3. Library.
4. Watch page.
5. Upload.
6. Browser tests, accessibility check and the closure of Phase 1.
