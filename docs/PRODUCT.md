# Visual Memory — Product Vision and Use Cases

> **Status: product direction, approved as documentation on 2026-12-22. Not an implementation plan.**
> This document is the source of truth for user-facing requirements and use cases. It describes what users should eventually be able to do. It does not approve any work: the approved phases are in [ARCHITECTURE.md, Section 15](ARCHITECTURE.md#15-delivery-phases), and every step still needs its own approval.
> How the system is built is described in [ARCHITECTURE.md](ARCHITECTURE.md). The engineering implications of this vision are in its [Section 17](ARCHITECTURE.md#17-long-term-direction), which refers back to this document and does not redefine the requirements.

## Contents

1. [How to read the status labels](#1-how-to-read-the-status-labels)
2. [Vision](#2-vision)
3. [Capabilities and their status](#3-capabilities-and-their-status)
4. [User experience](#4-user-experience)
5. [Use cases](#5-use-cases)
6. [Languages](#6-languages)
7. [External video sources](#7-external-video-sources)
8. [Before public exposure](#8-before-public-exposure)
9. [Open product decisions](#9-open-product-decisions)

---

## 1. How to read the status labels

Every capability and use case in this document carries one of these labels.

| Label | Meaning |
|-------|---------|
| **Implemented** | Exists in the code and is covered by tests. |
| **Approved** | Part of an approved phase in ARCHITECTURE.md, Section 15, and not built yet. |
| **Future** | Wanted, but not assigned to any phase. Its order and design need a separate approval. |
| **Deferred** | Future, and deliberately postponed until a named condition is met. |

| **Planned** | The direction and a target phase are approved (2026-12-28, ARCHITECTURE 17.11). The design and the building are not: each still needs its own approval. |

Nothing labelled Planned, Future or Deferred may be built as a side effect of other work.

## 2. Vision

Visual Memory should turn long videos into knowledge that can be searched, understood and questioned.

A user provides video content they are allowed to use. The system then understands what is shown, what is said and what is written on screen. The user can:

- find moments with a natural-language query, by what is seen, said or written;
- jump straight to the matching timestamp;
- read a full transcript with timestamps;
- read a summary, the main topics and a chapter breakdown;
- ask questions about the video and get answers with evidence;
- optionally test their own understanding with generated questions, and get feedback that points back to the relevant parts of the video.

The system should understand the content itself. It should not depend on file names, descriptions, thumbnails or manual tags, nor on keyword matching alone.

**Every kind of video.** The product is for video in general and not only for lectures: films, documentaries, sport, interviews, screen recordings, and videos without sound or with little change. The user never has to say which kind a video is (requirement of 2026-12-27).

**Possible audiences:** students, instructors, content creators, researchers, and organizations with recorded lessons or training material. These are directions to explore, not a decided market position.

## 3. Capabilities and their status

| Capability | Status | Where it is designed |
|------------|--------|----------------------|
| Upload an MP4 or WebM file with a title | **Implemented** as a backend API (Phase 1, step 1.7). Its interface is **implemented** (step 1.11). | ARCHITECTURE 10.3, 10.4, 11.5 |
| List videos and see their details | **Implemented** as a backend API (Phase 1, step 1.8). Its interface is **implemented** (step 1.11). The details include the video's playback address. | ARCHITECTURE 11.6 |
| Play a video and seek in it | **Implemented** as a backend API (Phase 1, step 1.9): the stored file, whole or one byte range, which is what a browser's video element needs to play and seek. Its interface is **implemented** (step 1.11). Playback and seeking were checked once in Chrome by an automated browser, not by a person (TESTING.md, "Browser playback check"). | ARCHITECTURE 8.1, 11.7 |
| Background indexing with a visible status | **Approved** (Phase 2). Being built: the ai-service processes jobs, but the backend sends none yet, so nothing is visible. | ARCHITECTURE 5, 6 |
| Search by what is seen, said or written on screen | **Approved** (Phase 3) | ARCHITECTURE 7.1, 7.2 |
| Jump from a search result to its timestamp | **Approved** (Phase 3, minimal demo player) | ARCHITECTURE 8.2, 8.3 |
| Measured retrieval quality | **Approved** (Phase 4) | ARCHITECTURE 9.1, 9.2 |
| Answers to questions, citing video moments | **Approved** (Phase 5) | ARCHITECTURE 7.3 |
| Custom neural network, adopted only if it beats the baseline | **Approved** (Phase 6) | ARCHITECTURE 9 |
| Delete a video | **Implemented** (Phase 1, step 1.13) | UC-16; ARCHITECTURE 11.10 |
| Rename a video | **Implemented** (Phase 1, step 1.13) | UC-16; ARCHITECTURE 11.11 |
| Find a video by its title | **Implemented** (Phase 1, step 1.13) | ARCHITECTURE 11.10 |
| Organize videos in courses and folders | **Implemented** (Phase 1, step 1.12) | UC-19; ARCHITECTURE 11.8 |
| A video's picture and length, prepared once by the server | **Approved** (Phase 2). The ai-service already prepares them; until they reach the interface the browser reads them from the video. | ARCHITECTURE 11.9 |
| Transcript view | **Future** | ARCHITECTURE 17.3 |
| Summary, topics and chapters | **Future** | ARCHITECTURE 17.3 |
| Web application: library, upload and playback | **Implemented** (Phase 1, step 1.11) | FRONTEND |
| Web application: the workspace tools of Section 4.3 | **Future** | Section 4; ARCHITECTURE 17.6 |
| Accounts, login and per-user access | **Future**. Required before public exposure. | Section 8; ARCHITECTURE 17.7 |
| Hebrew and cross-language support | **Deferred** until the English pipeline is built and measured | Section 6; ARCHITECTURE 17.2 |
| Knowledge assessment (quiz) and adaptive practice | **Deferred** until retrieval and evidence grounding are validated | Section 5.5; ARCHITECTURE 17.4 |
| External sources, including YouTube | **Deferred** until the core pipeline is built and validated | Section 7; ARCHITECTURE 17.5 |
| Asking back, several tasks in one question, follow-up questions, repeated events, clear outcomes when there is no answer | **Planned** (2026-12-28) | Sections 5.3 and 5.6; ARCHITECTURE 17.11 |
| Hosted deployment | **Deferred** until the product works locally | ARCHITECTURE 17.6 |
| First beta with 50 users | **Future**. Needs accounts, quotas, a hosted deployment and load tests first. | Section 8; ARCHITECTURE 17.12 |

## 4. User experience

**Status: partly built.** The library, uploading and the player were built in Phase 1, step 1.11, within the limits of [FRONTEND.md, Section 1](FRONTEND.md#1-scope-of-step-111). Everything else here is **Future** and describes the intended experience.

The product is meant to be a web application with two main places: a personal video library, and a workspace for each video. The frontend technology is chosen ([FRONTEND.md](FRONTEND.md)), and so are the layout, the navigation and the visual design of the screens that exist; those of the workspace with content will follow its functions.

### 4.1 Personal video library

The user can:

- see their videos and the status of each one;
- upload another video;
- search across their videos;
- open a video. Watching needs only the upload; the AI tools need the video to be ready;
- manage their own videos;
- understand why processing failed and what they can do about it.

A new user sees a helpful empty state, not a blank page. Uploads and processing always show clear feedback.

### 4.2 Uploading

The user picks a supported file and starts the upload. A title is optional: without one, the video gets the name of its file. Processing continues in the background, and the user does not have to stay on the upload screen.

The interface describes progress in user terms. These are **not** new backend states. They are derived from the two existing ones: the video's status (`UPLOADED`, `PROCESSING`, `INDEXED`, `FAILED`) and its ingestion job's status (`PENDING`, `SUBMITTED`, `PROCESSING`, `SUCCEEDED`, `FAILED`).

| What the user sees | Where it comes from |
|--------------------|---------------------|
| Uploading | The browser is still sending the file. The server has no record yet. |
| Uploaded | The upload answered `201`: the video is `UPLOADED` and its job exists. |
| Awaiting processing | The same server state as Uploaded, shown once the confirmation has passed: the video is `UPLOADED` and its job is `PENDING` or `SUBMITTED`. |
| Processing | The video is `PROCESSING`. |
| Ready | The video is `INDEXED`. Until Phase 3 it says "Processed", because nothing can be searched yet. |
| Failed | The video is `FAILED`. The interface explains the reason in user terms and offers the available next step. |

The exact mapping is confirmed when the status API is designed. Changing the backend state machine needs an explicit architectural decision.

### 4.3 Video workspace

Each video has a workspace with a player and five independent tools. The player works as soon as the video is uploaded; the tools need the video to be ready.

| Tool | What it offers |
|------|----------------|
| Overview | A summary, the key topics, and chapters with timestamps. |
| Search | Natural-language search inside the video, with results that jump to their timestamps. |
| Transcript | The spoken text with timestamps. It is searchable, and each line jumps to its position in the video. |
| Ask AI | Questions answered from the video's content, with evidence and timestamps. It says so when the video does not contain enough evidence. |
| Take Quiz | An optional knowledge assessment that the user starts explicitly. |

The tools do not depend on each other. A user can watch or search a video without reading a summary, asking a question or taking a quiz.

## 5. Use cases

The identifiers `UC-01` to `UC-19` are stable. Use cases are grouped by area, and each one lists its status and what it depends on. In all of them the primary actor is the **user**: a person who uses their own video library. Where a use case says "signed-in user", it depends on UC-01.

A use case labelled Approved is approved as far as its phase goes. Some scenarios ask for behaviour that the approved design does not define yet (for example an explicit "nothing relevant found"). Those are product requirements still to be designed, and they are listed in ARCHITECTURE 17.10, row 9.

### 5.1 Account

#### UC-01: Register and log in — **Future**

- **Objective:** have a private library that only this user can access.
- **Trigger:** the user opens the application without a session.
- **Preconditions:** none.
- **Main scenario:** the user registers or logs in, and reaches their library.
- **Alternatives and failures:** wrong credentials are rejected without revealing whether the account exists. Repeated failures are limited.
- **Outcome:** a session tied to this user. Every later request is checked against it.
- **Depends on:** an authentication and authorization design (ARCHITECTURE 17.7). User accounts are a stated non-goal of the current phases (ARCHITECTURE 1).

### 5.2 Library and upload

#### UC-02: Upload a supported video file — **Implemented**, the API and the interface (Phase 1, step 1.11)

- **Objective:** add a video to the library so that it can be watched and indexed.
- **Trigger:** the user chooses a file and a title and submits them.
- **Preconditions:** the file is MP4 or WebM and within the size limit.
- **Main scenario:** the system checks the title, the declared type and the file's signature, stores the file under a server-generated key, and records the video together with a pending indexing job. The user gets the new video's identifier at once. Running that job in the background is Phase 2 and is not built.
- **Alternatives and failures:** an invalid title, an unsupported or mismatched format, an empty file or a file over the limit is rejected with a clear reason, and nothing is stored. A request far beyond the size limit may have its connection closed instead (ARCHITECTURE 11.5). If the outcome of saving is unknown, the user is told to check the video before uploading again.
- **Outcome:** the video exists with status `UPLOADED`, and a `PENDING` indexing job exists.
- **Depends on:** nothing. Today there are no accounts, so the API must stay on a trusted network (Section 8).

#### UC-03: View the personal video library — **Implemented**, the API and the interface (Phase 1, step 1.11)

- **Objective:** see which videos exist and open one.
- **Trigger:** the user opens the library.
- **Preconditions:** none. An empty library is a valid state.
- **Main scenario:** the system lists the user's videos with title, status and upload time, a page at a time, newest first.
- **Alternatives and failures:** an empty library shows guidance for the first upload. In a very large library only about the newest 10,000 videos can be paged through, although the total shown counts all of them; the rest are reached by opening a video directly, and later by search. If videos are added while the user moves between pages, a video can appear on two pages or be skipped.
- **Outcome:** the user can choose a video to open.
- **Depends on:** the catalog API (ARCHITECTURE 11.6). Showing only the user's own videos depends on UC-01: today the API lists every video to anyone who can reach it.

#### UC-04: Monitor video processing status — **Approved** (Phase 2); the interface is **Future**

- **Objective:** know whether a video is ready, and what happened if it is not.
- **Trigger:** the user looks at a video in the library after uploading it.
- **Preconditions:** the video was uploaded (UC-02).
- **Main scenario:** the system shows the current state in the user terms of Section 4.2, and updates it as indexing progresses.
- **Alternatives and failures:** when processing fails, the user sees a safe explanation and the recovery options that exist. The option is "Try again", which processes the video once more (approved on 2026-12-27, ARCHITECTURE 5.7).
- **Planned:** a video that was processed only in part says which part is missing, for example "on-screen text was not analysed". "Ready" alone would promise too much.
- **Outcome:** the user knows when the video can be searched.
- **Depends on:** the job lifecycle (ARCHITECTURE 5 and 6).

#### UC-16: Manage personal video content — **Implemented** (Phase 1, step 1.13)

- **Objective:** rename or remove one's own videos.
- **Trigger:** the user chooses a management action on a video.
- **Preconditions:** the video belongs to the user.
- **Main scenario:** the user confirms the action. For removal, the system deletes the video, its file and everything derived from it (transcript, extracted text, embeddings, summaries, assessment data).
- **Alternatives and failures:** removal while the video is being processed is refused (the target API answers `409`, ARCHITECTURE 11.1). A partial failure must not leave derived data behind without the video.
- **Outcome:** the library reflects the change, and removed content can no longer be found by search.
- **Built today:** renaming a video, from its menu in the library or in the sidebar (ARCHITECTURE 11.11), and deleting a video, its file and its jobs, after a confirmation and for good (ARCHITECTURE 11.10). Derived data does not exist before Phase 2; deleting it is designed there. Retention rules are listed in ARCHITECTURE 17.7.

#### UC-19: Organize videos in courses and folders — **Implemented** (Phase 1, step 1.12)

- **Objective:** keep the videos of each course together, and find them quickly.
- **Trigger:** the user creates a folder in the library, or moves a video into one.
- **Preconditions:** none.
- **Structure:** two levels. A folder at the top level is a **course** ("Data Structures"). A course can contain folders ("Lectures", "Exams"), and those cannot contain more folders. A video is in one place: in a course, in a folder of a course, or in neither.
- **Main scenario:**
  1. The user chooses "Create folder" and gives a name. At the top level this creates a course; inside a course it creates a folder.
  2. The user moves a video there, or chooses the place while uploading. A video is moved by dragging it onto a course or a folder, in the library or in the sidebar, or with "Move to folder" in its menu. The menu does the same without a mouse: with the keyboard or on a phone.
  3. The library shows the courses and the videos that are in none. Opening a course shows its folders and the videos directly in it. The dashboard still shows the newest videos from everywhere.
- **Names:** 1 to 100 characters, with at least one visible one. Two folders in the same place cannot have the same name, and upper and lower case count as the same. "Lectures" can exist in two courses. The user can rename a course or a folder.
- **Deleting:** no video is ever deleted with a folder.
  - An empty folder is deleted at once, without a question.
  - If it contains videos or folders, a message first says how many, and that the videos will move back to My Library. Only after the user confirms are the folder and its inner folders deleted. A course whose inner folders are all empty asks as well.
- **Alternatives and failures:** a name that is taken or not valid is refused with a reason, and the user's text stays in the form. If moving a video fails, it stays where it was, with a message. If the chosen folder was deleted while a video was uploading, the video is saved in My Library and the user is told.
- **Outcome:** the library shows the videos by course.
- **Not included:** more than two levels, a video in several folders, moving a folder into another one, and course progress.
- **Depends on:** the folder API (ARCHITECTURE 11.8). Private folders for each user depend on UC-01.

### 5.3 Watching and finding

#### UC-05: Watch a video and navigate its timeline — **Implemented**, the API and the player (Phase 1, step 1.11)

- **Objective:** watch a video and move freely to any point in it.
- **Trigger:** the user opens a video.
- **Preconditions:** the video exists. It does not have to be indexed.
- **Main scenario:** the player loads the video and the user seeks to any position without downloading the whole file.
- **Alternatives and failures:** an unknown or removed video is reported as not found.
- **Outcome:** the user watches from the position they chose.
- **Depends on:** the content endpoint with Range requests (ARCHITECTURE 8.1, 11.7). Whether a given browser can decode a given file is not checked by the server. Restricting playback to the user's own videos depends on UC-01: today anyone who can reach the API can play any video.

#### UC-06: Search for information within a video — **Approved** (Phase 3, search API and demo player); the workspace tool is **Future**

- **Objective:** find the moments of one video that match a question or description.
- **Trigger:** the user types a natural-language query in the video's Search tool.
- **Preconditions:** the video is indexed.
- **Main scenario:** the system returns ranked moments with start and end times, and shows which signal matched: the picture, the speech or the on-screen text. Choosing a result jumps the player to its start.
- **Alternatives and failures:** when nothing relevant is found, the system says so and does not return weak matches as if they were good ones.
- **Planned:**
  - *Several occurrences:* "when does the red car appear?" returns every occurrence that was found, in the order of the video, and the user can go from one to the next. One occurrence is shown once, although the picture and the speech both matched. The number is presented as "found", because there can be more.
  - *Typing errors and other words:* the search still looks for what was typed. If a correction was used, the user sees it and can undo it.
  - *Nothing clear:* related moments may be offered, separately and under their own heading, never mixed with the results.
  - *Not found, not analysed, incomplete, and a failure of the system:* these are different messages (Section 5.6).
- **Outcome:** the user is at the relevant moment.
- **Depends on:** the indexing pipeline and baseline retrieval (ARCHITECTURE 6 and 7).

#### UC-07: Search across available authorized videos — **Approved** (Phase 3, search API and demo player); the library interface is **Future**

- **Objective:** find matching moments in any video the user may access.
- **Trigger:** the user searches from the library.
- **Preconditions:** at least one indexed video.
- **Main scenario:** as UC-06, with each result also naming its video.
- **Alternatives and failures:** videos that are not indexed yet are not searched, and the interface makes that visible.
- **Planned:** a search that could cover only some of the videos in time shows the results it has, and names what was not searched.
- **Outcome:** the user opens the right video at the right moment.
- **Depends on:** as UC-06. Restricting results to the user's own videos depends on UC-01.

#### UC-08: View a timestamped transcript — **Future**

- **Objective:** read what was said, and use the text to navigate.
- **Trigger:** the user opens the Transcript tool.
- **Preconditions:** the video is indexed and contains speech.
- **Main scenario:** the system shows the transcript in order, with timestamps. The user can search inside it, and choosing a line jumps the player to it.
- **Alternatives and failures:** a video without speech shows that no transcript exists. Recognition errors are possible, and the transcript is presented as machine-generated.
- **Outcome:** the user can read and navigate by text.
- **Depends on:** speech recognition from the indexing pipeline (Phase 3). The pipeline stores transcript text per segment for search; presenting a full transcript needs its own design.

#### UC-09: View a video summary and chapter breakdown — **Future**

- **Objective:** understand what a video covers without watching all of it.
- **Trigger:** the user opens the Overview tool.
- **Preconditions:** the video is indexed.
- **Main scenario:** the system shows an overall summary, the key topics, and chapters with timestamps. Each chapter and topic links to the part of the video it came from.
- **Alternatives and failures:** when there is too little content to summarize, the system says so. Generated text is marked as AI-generated.
- **Outcome:** the user knows which parts are worth watching.
- **Depends on:** grounded summarization (ARCHITECTURE 17.3).

#### UC-10: Ask natural-language questions about a video — **Approved** (Phase 5, through the search API); the workspace tool is **Future**

- **Objective:** get an answer that is based on the video, with proof.
- **Trigger:** the user asks a question in the Ask AI tool.
- **Preconditions:** the video is indexed.
- **Main scenario:** the system retrieves the relevant moments, writes an answer from them, and cites the moments it used. The answer is marked as AI-generated, and the user can jump to each cited moment.
- **Alternatives and failures:** when the evidence is insufficient, the system says so and does not guess. If the answering component is unavailable, plain search still works.
- **Planned:**
  - *Several questions at once:* the user can ask another question while the first is still being answered. Each has its own progress, answer and error, and can be cancelled or repeated on its own.
  - *Several tasks in one question:* "When is rotation explained, and what is the difference between LL and LR?" is answered in parts, each with its own moments. A part without evidence says so, and the others are still answered.
  - *An ambiguous question:* "when does he talk about the tree?" in a video about two kinds of tree gets a short question back, with options from this video. The user can also skip it and see the results for all of them.
  - *A follow-up question:* "and what comes after that?" is understood from the conversation about **this video**. The user can see how the question was understood, and can start anew. The conversation is not kept after the page is closed. A conversation never brings in content from another video.
  - *No evidence:* the answer says what was searched and that nothing was found there. It offers related moments, if there are any.
- **Outcome:** an answer the user can verify against the video.
- **Depends on:** retrieval (Phase 3) and the grounded answering mode (ARCHITECTURE 7.3).

### 5.4 Preferences and sources

#### UC-17: Select language preferences — **Deferred** until the English pipeline is built and measured

- **Objective:** use the interface, and read summaries and answers, in the preferred language.
- **Trigger:** the user changes the language setting.
- **Preconditions:** the chosen language is supported.
- **Main scenario:** the interface switches language, including right-to-left layout for Hebrew. Generated summaries and answers use the preferred language, while the original transcript stays in the language that was spoken.
- **Alternatives and failures:** where a capability is weaker in one language, the interface says so and does not hide it.
- **Outcome:** the user works in their language.
- **Depends on:** Section 6.

#### UC-18: Connect video content from an authorized external source — **Deferred** until the core pipeline is built and validated

- **Objective:** work with a video that is hosted elsewhere.
- **Trigger:** the user adds content from a supported external source.
- **Preconditions:** the source is supported, and the user and the system are permitted to use the content in the way requested.
- **Main scenario:** the system adds the item to the library and shows clearly which capabilities are available for this source.
- **Alternatives and failures:** an unsupported or unauthorized source is refused with an explanation. A source that allows only embedded playback gets playback only, without analysis.
- **Outcome:** the item appears in the library with its real capabilities visible.
- **Depends on:** Section 7.

### 5.5 Learning — **Deferred**

These use cases are deferred until retrieval and evidence grounding are validated. Assessment is always optional and never blocks watching, searching, the transcript or the summary.

#### UC-11: Start an optional knowledge assessment

- **Objective:** check one's own understanding of a video.
- **Trigger:** the user chooses Take Quiz.
- **Preconditions:** the video is indexed.
- **Main scenario:** the user may choose the number of questions, the difficulty, the format and a topic or chapter. The system generates questions that are grounded in the video, each with identifiable supporting evidence.
- **Alternatives and failures:** when the video cannot support good questions, the system says so and does not invent material.
- **Outcome:** an assessment ready to be answered.

#### UC-12: Answer generated assessment questions

- **Objective:** answer the questions in one's own words or by choosing an option.
- **Trigger:** an assessment was started (UC-11).
- **Preconditions:** UC-11.
- **Main scenario:** the user answers multiple-choice and open questions. Open questions can ask for a concept, a comparison, an application to a scenario or an analysis. The user can leave and continue later.
- **Alternatives and failures:** unanswered questions are recorded as unanswered, not as wrong.
- **Outcome:** a set of answers ready for evaluation.

#### UC-13: Receive assessment results, explanations and feedback

- **Objective:** learn what was understood and what was not, and why.
- **Trigger:** the user submits their answers.
- **Preconditions:** UC-12.
- **Main scenario:** each answer is judged as correct, partially correct or incorrect, by its meaning and reasoning and not by exact wording. The user gets an explanation for each judgement, the misunderstood concepts, and the timestamps of the supporting material.
- **Alternatives and failures:** when an answer is ambiguous, or the system cannot judge it with confidence, it says so and does not give a confident grade.
- **Outcome:** results that explain, not only a score.

#### UC-14: Navigate to relevant video sections for revision

- **Objective:** review exactly the material behind a mistake.
- **Trigger:** the user follows a reference from the feedback.
- **Preconditions:** UC-13.
- **Main scenario:** the player opens at the cited moment.
- **Alternatives and failures:** feedback never cites a moment that does not exist in the video.
- **Outcome:** the user rewatches the relevant section.

#### UC-15: Practice weak topics and reassess understanding

- **Objective:** improve in the areas where the user struggled.
- **Trigger:** the user asks for more practice after an assessment.
- **Preconditions:** at least one completed assessment.
- **Main scenario:** the system generates additional questions focused on the weak topics, and the user repeats the cycle: watch, understand, assess, get feedback, review, reassess.
- **Alternatives and failures:** as UC-11 and UC-13.
- **Outcome:** a record of progress on the weak topics.

**What all learning use cases depend on:** validated retrieval and grounding; quality checks of questions, reference answers and grading (ambiguity, factual support, consistency, relevance); and stored per-user learning data, which depends on UC-01. See ARCHITECTURE 17.4.

### 5.6 What the system says when it has no full answer

**The first rule is already in force** (ARCHITECTURE 6.3): the system never claims that something did not happen because it was not found. Pictures are samples, some seconds can be missing, and models make mistakes. It says "I did not find this in what was analysed", and never "this is not in the video".

The rest is **Planned** (2026-12-28). It applies to UC-06, UC-07 and UC-10.

| Situation | What the user learns | What the user can do |
|---|---|---|
| Nothing was found | Which kinds of content were searched: picture, speech, on-screen text | Ask in other words; look at related moments, if there are any |
| Something relevant was found, but it does not answer the question | The moments, and that they are no answer | Watch them; ask more exactly |
| The question can be understood in several ways | The options | Choose one, or see all |
| A kind of content was not analysed | Which one | Use the others; process the video again, if that would help |
| A part of the video is missing | Which part of the time | Watch that part |
| The answer is incomplete, because time ran out | What is there, and what is not | Try again |
| Too many requests from this user | That it is a limit, and when to try again | Wait; the text of the question stays |
| The system is overloaded | That the problem is temporary and not the question | Try again; watching the video still works |

An overload is never shown as "nothing found".

## 6. Languages

**English comes first** (approved direction, 2026-12-22). The first AI pipeline is built, tested and measured in English only. Hebrew is added after that, based on measured results.

When Hebrew is added, the product should support:

- transcription and on-screen text recognition in English and Hebrew;
- search where the question and the video are in different languages;
- summaries and answers in the user's preferred language;
- videos that mix Hebrew and English speech;
- an interface in English and Hebrew, with right-to-left layout.

No model is assumed to work equally well in both languages. Models are chosen by evaluation, and no multilingual infrastructure is built before it is needed.

## 7. External video sources

**Direct upload of MP4 and WebM files is the way videos enter the product.** Other sources are deferred until the core pipeline is built and validated.

Possible later sources: files the user owns that are stored elsewhere, authorized cloud storage, properly licensed media collections, and YouTube through its official and permitted mechanisms.

For any external source, these are different activities, and permission for one does not imply permission for another:

1. playing the video in the provider's official embedded player;
2. reading metadata through a permitted API;
3. jumping to a timestamp;
4. reading an authorized transcript;
5. accessing the picture and sound for full AI analysis;
6. training a model on the content, or creating derived data from it.

**Being able to play or embed a video does not permit downloading it, extracting frames, transcribing it, creating derived data or analysing it with AI.**

The product will therefore:

- show, for each source, which capabilities are really available;
- never promise that an arbitrary YouTube link gets the same analysis as an uploaded file;
- never download, scrape or work around a platform's restrictions.

Any use of external content must follow copyright law, the platform's terms and developer policies, and the permissions actually granted.

## 8. Before public exposure

The current system is for local development on a trusted network. It is **not ready for unrestricted public use**: there are no accounts, no access control and no rate limiting.

Opening it to the public requires a separate security and operations review. The requirements are listed in ARCHITECTURE 17.7. From the user's point of view they mean:

- only the owner can see or search their videos, transcripts, summaries and results;
- uploads and processing have limits and quotas;
- removing a video also removes what was derived from it;
- failures in background processing are recovered or reported, never lost silently.

The first step outside is meant to be a beta with 50 users. What it needs beyond this list, and how it is measured, is the milestone in ARCHITECTURE 17.12. It is recorded and not approved for building.

## 9. Open product decisions

Each needs approval before the related work starts. Architectural open decisions are in ARCHITECTURE.md, Section 16.

1. The order in which Future and Deferred capabilities are built, and which phase each belongs to. Only the stated conditions of the Deferred ones are fixed.
2. The primary audience and market position.
3. Screen layouts, navigation and visual design of the library and the workspace.
4. The recovery options offered when processing fails (for example a retry).
5. ~~Whether renaming a video is part of UC-16.~~ Decided on 2026-12-26: it is (ARCHITECTURE 11.11).
6. The assessment formats, difficulty levels and settings offered in the first version of UC-11.
7. Which external sources are supported first, and with which capabilities.
8. Hosted service, self-hosted option, or both.
9. How the scenarios that the approved design does not define yet are specified: "nothing relevant found" in search, "not enough evidence" in answers, marking of generated text, and the explanation shown for a failed video (ARCHITECTURE 17.10, row 9).
10. ~~Which of the proposals of 2026-12-28 are adopted.~~ Decided on 2026-12-28: directions and target phases are in [ARCHITECTURE.md, Section 17.11](ARCHITECTURE.md#1711-planned-directions-questions-evidence-and-load).
11. Whether conversations are ever kept. Decided on 2026-12-28 for now: only the open conversation, about the current video.
12. Whether a question may start a new analysis of a part of the video, which can take minutes and costs computing time. Not before the failure analysis of Phase 4.
