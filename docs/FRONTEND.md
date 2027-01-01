# Visual Memory — Frontend

> **Status: APPROVED (2026-12-26). All steps of Section 6 are built.** This document describes the web frontend of Phase 1, step 1.11: its technology, structure and rules.
> It does not repeat other documents. The user experience is in [PRODUCT.md, Section 4](PRODUCT.md#4-user-experience), the API contract in [ARCHITECTURE.md, Section 11](ARCHITECTURE.md#11-rest-api-communication), and the reasons and approval in [PROCESS.md](PROCESS.md). The visual design will get a document of its own when its specification is approved.

## 1. Scope of step 1.11

| In scope | Not in scope |
|----------|--------------|
| Application shell: collapsible side navigation, dark and light theme | Search inside videos, transcript, summaries, answers, quizzes |
| Welcome page and dashboard; what has no data yet is shown as empty | Study goals, study time, exams |
| Library: the list of videos, with paging | Accounts and login |
| Watch page: video details and the player | Bookmarks, notes |
| Upload of one file with a title, with progress and cancel | Several uploads at once |
| Loading, empty, error and unavailable states | Thumbnails and durations from the server (Phase 2). Until then the browser reads both from the video file (`VideoThumbnail`) |
| Tests and a CI job | A hosted deployment |

- The interface is in English.
- The application shows no invented results. A control whose function does not exist yet is shown only if the design needs it, and then it is disabled and says "Coming soon": for example the sort order. Until Phase 2 no video is processed, and the interface must not suggest otherwise.

## 2. Technology

Versions were checked against the npm registry on 2026-12-26. Exact versions are pinned in `package.json` and `package-lock.json`.

| Tool | Version | Used for |
|------|---------|----------|
| Node.js | 26 (LTS) | Running the tools |
| React | 19.3.1 | Components |
| TypeScript | 6.0.3 | Type checking. Not 7.x yet: typescript-eslint 8.77 supports versions below 6.1 only |
| Vite | 8.4.6 | Development server, proxy and build. It does not check types, so `tsc --noEmit` runs as a step of its own |
| Tailwind CSS | 4.3.5 | Styling. Needs Chrome 111, Safari 16.4 or Firefox 128, or newer |
| Base UI | 1.10.0 | The behaviour of the dialog, the menu and the tabs: focus, keyboard, screen readers. The look is ours |
| React Router | 8.5.5 | Navigation, in declarative mode. Loading data is TanStack Query's job |
| TanStack Query | 5.108.10 | Data from the server: loading, caching, refreshing after an upload |
| `fetch` | built into the browser | Every request except the upload |
| Axios | 1.23.0 | The upload only: it reports progress and can be cancelled |
| Lucide | 1.96.0 | Icons |
| Vitest, jsdom | 5.1.2, 31.3.0 | Unit and component tests |
| React Testing Library | 16.3.3 | Finding elements in component tests by accessible role and name |
| ESLint | 10.17.0 | Linting, with typescript-eslint and the React Hooks rules |
| Playwright for Python | 1.66.1, in `ai-service/uv.lock` | Browser tests, on the existing end-to-end harness. Its pytest plugin is not needed for two tests |

**Considered and not used:**

| Tool | Instead |
|------|---------|
| shadcn/ui | Approved at first. Its components are styled wrappers around Base UI that bring more packages and other color names; with our own tokens, using Base UI directly is less code |
| React Dropzone | A file input and the browser's own drag events: there is one file |
| Redux or another global store | React state; context for the theme only |
| A player library | The browser's `<video controls>` |
| eslint-plugin-jsx-a11y | It does not support ESLint 10. Accessibility is checked by role and name in component tests, and with the keyboard in browser tests |

**Later, only with the feature that needs them, and each with its own approval:** Embla Carousel (search results, Phase 3; check CSS scroll snap first; Section 7), Recharts (learning analytics), PDF export. Tauri is a possible desktop package, not a decision. It needs a static build without server-side rendering, which is what Vite produces here.

## 3. Structure

```
frontend/src/
├── main.tsx
├── app/             welcome page, application shell, routes, theme
├── api/             one function per endpoint, response types, ApiError
├── features/
│   ├── dashboard/   overview after entering
│   ├── library/     list of videos
│   ├── progress/    how the studies go
│   ├── settings/    theme and language
│   ├── upload/      upload dialog and its progress
│   └── watch/       video details and player
├── components/      parts that several features use
│   ├── folder/      loading folders, their tree, choosing one, moving and dragging videos
│   ├── server/      the states of data from the server, and the message when loading fails
│   ├── study/       study data: the courses are the user's folders, the rest does not exist in the backend yet
│   ├── theme/       dark and light theme
│   ├── ui/          buttons, panels, tabs, progress bars
│   └── video/       video card, title, status, formats
├── preview/         every screen in every state, with sample data; development only
└── styles/          tokens.css: every color, for both themes
```

- A feature may use `api/` and `components/`. It never imports from another feature; `app/` connects them, for example by giving pages the upload button.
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
   - **Cancelling does not promise that nothing is saved.** The progress that is shown is a little behind, so the server can have the whole file already. The message says so. Nothing is deleted automatically: a wrong guess would delete a video.
   - The library is loaded again two seconds after cancelling, and once more when the message is closed. At once would be too early: in an experiment on one computer the server finished 0.02 to 0.4 seconds after the click. *Limit:* if a server needs longer than two seconds and the message stays open, the list is out of date until the message is closed or the page loads its data again.
4. After `UPLOAD_OUTCOME_UNKNOWN`, or a connection lost after the bytes were sent, the user is asked to check the library before trying again.
5. An upload is never repeated automatically, and it has no time limit: a large file can take long.

**Known gap: the size limit.** The limit (`VIDEO_MAX_UPLOAD_SIZE`, 1 GB by default) is not available through the API. A file over it is refused at once, and the connection is closed while the browser is still sending (ARCHITECTURE 10.6). Chromium showed the right message every time it was tried (1 to 1,100 MB); another browser may see a lost connection. A small read-only endpoint for the limit was approved in principle as a separate backend change. Until it exists, the message for a lost connection mentions file size as a possible cause.

### Paging

The end of the list is the smaller of `totalPages` and the offset limit of 10,000 videos (ARCHITECTURE 11.6). The API has one order only, so the interface offers no other: sorting only the visible page would mislead.

### Folders

- The address holds the open folder too (`/library?folder=<id>&page=2`), so a refresh, a link and the back button keep it. The top level asks for `folder=none`: the other videos are in the courses above them.
- The API sends all folders in one list. The sidebar, the library, the upload dialog and the dashboard share it (`useFolders`).
- After every change, successful or not, folders and videos are loaded again. Requests that still run are cancelled first (`loadAgain.ts`): their answer can be from before the change. Nothing moves on the screen before the server agreed, so nothing has to move back after a failure.
- The sidebar shows the folders as a tree. A click on a folder opens its page and shows its folders and videos below it; another click hides them. The arrow does this without leaving the page. "My Library" itself opens and closes in the same way. The videos of a folder are loaded only when it is expanded, at most one page of them.
- A video in the tree shows a small frame and its length (`VideoFrame`, the same as on the cards). Folders and videos have the same menu there as in the library, so they can be renamed, moved or deleted from every page.
- Dragging uses the browser's own drag and drop, with a data type of our own, so that a file from the computer cannot be dropped on a folder by mistake. "Move to folder" in the menu does the same with the keyboard and on a phone.
- Short messages about a finished or failed change appear at the bottom of the page (`useNotice`).

### Searching

The search runs when the user presses Enter, and its text is in the address (`/library?title=avl`). So the address alone says what is shown: a refresh and the back button need no code of their own, and no request is sent for half a word. The server searches the titles; the names of folders are searched in the browser, which has all of them.

### Three states of every screen

Every screen is built for three states from the start: no connection, connected but still empty, and with data. A page therefore has two parts. The page component loads the data (`DashboardPage`), and a view shows it (`DashboardView`). The view gets everything as props, so it can be shown in every state before the backend has the data.

- Study data (goals, summaries, chapters, answers) comes from two hooks, `useStudyOverview` and `useVideoStudy`, which return "nothing yet" today, except the courses, which are the folders at the top level. When the API provides the data, they are the place to connect it. The types are the frontend's own guess and may change then.
- `/preview` shows each view in each state with sample data. It exists on the development server only and is not part of the build.
- With no internet connection the message says that the user is offline; when only the server does not answer, it says so. When the connection returns, the data is loaded again by itself.

### When something is missing

Every screen is designed together with what it shows when its data is not there. The full design (courses, progress, summaries, answers) stays the goal; a part of it is added when its data exists.

| Screen | Situation | What the user sees | Step |
|--------|-----------|--------------------|------|
| All | Unknown address | "Page not found" and a link to the dashboard | 2 |
| All | The browser blocks storage, or the saved theme is not valid | Dark mode; switching still works until the page is closed | 2 |
| All | Narrow screen | The sidebar starts collapsed | 2 |
| Dashboard | No videos yet | "Welcome to Visual Memory" instead of "Welcome back", and "No videos yet" | 4 |
| Dashboard | No courses, goal, study time or exams, because nothing provides them yet | A short explanation, or a dash in place of the number; never an invented value | 4 |
| Dashboard | Backend not reachable | An error with "Try again"; the number of videos is a dash, not 0 | 4 |
| Library | No videos yet | An explanation and a way to upload the first one | 3, upload in 5 |
| Library | Still loading; backend not reachable | Placeholders; an error with "Try again" | 3 |
| Library | The browser cannot read a frame or the length from the file | A background with an icon; the length is left out, never `0:00` | 3 |
| Library | Refreshing the list fails while videos are shown | The videos stay, with the error above them | 3 |
| Library | A page number in the address that is not valid, or after the last page | "This page does not exist" and a link to the first page | 3 |
| Library | No internet connection, with the backend on the same computer | The library works as usual | 3 |
| Library | A very long title | Cut to fit, with the full title available | 3 |
| Watch | No such video | "Video not found" and a link to the library | 6 |
| Watch | The stored file is unavailable, or the browser cannot play it | An explanation in place of the player | 6 |
| Watch | Not processed yet | The video plays; its status says that it waits for processing | 6 |
| Upload | No title | The video gets the name of its file, without the extension | 5 |
| Upload | Wrong type, empty file, several files, a title over 200 characters | A message before anything is sent | 5 |
| Upload | The page is closed or reloaded while sending | The browser asks first | 5 |
| Upload | Too large, connection lost, outcome unknown | See *Upload* above | 5 |

## 5. Tests

| Level | Tool | What it checks |
|-------|------|----------------|
| Unit | Vitest | Error mapping, paging limits, title rules |
| Component | Vitest, React Testing Library | Each page's states, with the functions of `api/` replaced |
| Browser | Playwright for Python | Two scenarios against the real backend jar: upload into a folder and play; rename, move, find and delete (TESTING.md) |

Browser tests are written in Python because the end-to-end harness of `ai-service/tests/e2e` already starts the backend on a throwaway database and storage directory, and checks that they are isolated. The cost is a second language for testing the frontend.

## 6. Implementation steps

1. **Done:** project skeleton, tools and CI job. Vite's proxy was checked against the real backend jar, once, with a script that is not kept. The development server and the preview server gave the same answers as the backend itself:
   - a 400 MB upload is saved and played back byte for byte, while Vite's memory grows by about 90 to 125 MB, so the file is not held in memory;
   - `206`, `416`, `HEAD`, a playback abandoned part-way and `X-Request-ID` pass through;
   - an upload cancelled after 60 MB leaves no video, no stored file and no temporary file;
   - an upload over the limit is `413`, or a closed connection when it is far over it;
   - with the backend stopped, the proxy answers `502` with an empty body, so the interface must accept an error that is not a problem document.
2. **Done:** design tokens, dark and light theme, application shell. The sidebar lists only pages that exist: the upload entry comes with step 5.
3. **Done:** library. The address holds the page number, counted from 1 (`/library?page=2`); the API counts from 0. Cards or rows, as the user chooses. Sorting is shown disabled.
4. **Done:** welcome page (`/`) and dashboard (`/dashboard`). "Get started" leads straight to the dashboard. Registration and login are to come between the two, as a separate phase that starts in the backend.
5. **Done:** upload, one video at a time. It goes on while the user moves between pages. The open folder is offered as the destination. The title written by AI is shown disabled.
6. **Done:** watch page with the player. Summary, transcript, notes, bookmarks, questions and chapters show that they are empty. The progress and settings pages were added too.
7. **Done:** browser tests and an accessibility check (PROCESS.md, 1.11).

## 7. Planned: questions and moments

> **Status: direction approved on 2026-12-28. Not built, and no approval to build.** What the user should experience is in [PRODUCT.md, Sections 5.3 and 5.6](PRODUCT.md#53-watching-and-finding); target phases and acceptance criteria are in [ARCHITECTURE.md, Section 17.11](ARCHITECTURE.md#1711-planned-directions-questions-evidence-and-load). This section says only what the interface would need.

The approved design stays: the same shell, colors from `tokens.css`, panels, buttons and tabs, and the places that the watch page already has for questions. No new visual language, and nothing here is shown before the backend can do it.

**Each question is a unit of its own.** It has its own state, and a list of questions is not one big "loading":

| State | What is shown | What the user can do |
|---|---|---|
| Waiting, searching, answering | The question and its present step, without an invented percentage | Cancel |
| Answered | The answer, marked as AI-generated, and its moments | Jump to a moment; ask a follow-up |
| Partly answered | The finished parts, and a line for each part without a result | Try the missing part again |
| Needs a clarification | A short question with options as buttons, and "Show all" | Choose, skip, or write anew |
| Not enough evidence | The relevant moments, and that they do not answer the question | Watch them; ask more exactly |
| Nothing relevant found | "Not found in what was analysed", and what was searched | Ask in other words |
| Not analysed or incomplete | Which kind of content or time is missing | Use what exists |
| Limit reached | When the next question is possible (`Retry-After`) | Wait; the text stays |
| Overloaded, or not reachable | That it is temporary | Try again |
| Cancelled | The question, quietly | Ask again |

Rules:

- **Cancel** ends the waiting in the browser at once (`AbortSignal`, which every `GET` has already). That does not stop the calculation on the server (ARCHITECTURE 17.11), so the interface says "Cancelled" and does not promise that the work stopped or that the limit is free again. An answer that still arrives is dropped. Cancelling a question does not touch the others.
- **Try again** is the user's decision after a limit or an overload. TanStack Query's automatic repetition (Section 4) would repeat a `503` three times and add to the overload, so questions need a rule of their own. A `429` is a `4xx` and is not repeated today. `ApiError` does not keep `Retry-After` yet.
- **Results and suggestions are apart.** Related moments have their own heading below the results, and look different without color alone. If there are only suggestions, the page says first that there is no clear match.
- **No percentage of confidence.** Scores of the search only order the results. A number is shown only if the backend sends a calibrated one. "Matched in: speech, on-screen text" is shown instead.
- **A correction is visible:** "Showing results for *rotation*. Search for *rotaton* instead."
- **Texts by `code`,** as for all errors. No message says that something is not in the video.
- Questions, answers and text from the video are shown as text (Section 4, *Untrusted text*).

**Several moments: a horizontal row.** Cards with a frame, the time and the signals that matched, in the order of the video, with "3 of 7 found".

- Previous and Next buttons, the arrow keys and swiping do the same. The active moment is marked, and choosing it moves the player.
- Occurrences of the same event are one group. Moving between them does not change the question.
- The number is the number of moments *found*.
- Try CSS scroll snap before adding Embla Carousel (Section 2). Logical properties, so that the row works from right to left.
- Reduced motion is respected. New results are announced to screen readers without moving the focus.

**Tests it would need:** two questions that end in the opposite order; cancelling one of them; every state of the table in `/preview` and in a component test; the row with the keyboard only; texts for `429` and `503`.
