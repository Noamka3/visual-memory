"""End-to-end: the main things a user does, in a real browser, down to the backend jar.

Run with ``uv run pytest -m e2e`` after building the backend jar (see docs/TESTING.md). The details
of every screen are covered by the frontend's own tests; here only the whole chain is checked.
"""

from collections.abc import Iterator
from pathlib import Path

import pytest
from playwright.sync_api import Page, expect, sync_playwright

from tests.e2e.conftest import RunningService
from tests.e2e.video_api import MP4_HEADER, get, multipart, unfinished_uploads, upload

pytestmark = pytest.mark.e2e

# WebM, because Playwright's Chromium cannot play MP4. Four seconds of a test picture.
LECTURE = Path(__file__).parent / "files" / "lecture.webm"


@pytest.fixture
def page(frontend_url: str) -> Iterator[Page]:
    """A new browser with the library open."""
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch()
        page = browser.new_page()
        page.goto(f"{frontend_url}/library")
        yield page
        browser.close()


def create_folder(page: Page, name: str) -> None:
    page.get_by_role("main").get_by_role("button", name="Create folder").click()
    page.get_by_label("Name", exact=True).fill(name)
    page.get_by_role("button", name="Create", exact=True).click()
    expect(page.get_by_role("dialog")).to_have_count(0)


def choose_action(page: Page, title: str, action: str) -> None:
    """Chooses an action in the menu that a video has in the library."""
    page.get_by_role("main").get_by_role("button", name=f"Actions for {title}").click()
    page.get_by_role("menuitem", name=action).click()


def test_a_video_is_uploaded_into_a_folder_and_played(page: Page) -> None:
    library = page.get_by_role("main")
    create_folder(page, "Algebra")
    library.get_by_role("link", name="Algebra").click()
    expect(page.get_by_role("heading", level=1, name="Algebra")).to_be_visible()

    library.get_by_role("button", name="Upload video").click()
    page.get_by_label("Video file").set_input_files(LECTURE)
    page.get_by_role("button", name="Upload", exact=True).click()

    # Without a title the video is called like its file. The browser reads the length from the file.
    video_link = library.get_by_role("link", name="lecture", exact=True)
    expect(video_link).to_be_visible()
    expect(library.get_by_text("0:04")).to_be_visible()

    video_link.click()
    expect(page.get_by_role("heading", level=1, name="lecture")).to_be_visible()
    player = library.locator("video")
    player.evaluate("video => { video.muted = true; return video.play() }")
    expect(player).to_have_js_property("ended", True)


def test_a_video_is_renamed_moved_found_and_deleted(
    page: Page, backend: RunningService, video_storage_dir: Path
) -> None:
    # The other modules use the same database, so the new title is one that no other video has.
    status, _, uploaded = upload(backend.base_url, multipart("Draft", "a.mp4", "video/mp4", MP4_HEADER))
    assert status == 201
    [stored_file] = video_storage_dir.rglob(f"{uploaded['videoId']}*")
    library = page.get_by_role("main")
    page.reload()

    choose_action(page, "Draft", "Rename")
    page.get_by_label("Name", exact=True).fill("עצי AVL")
    page.get_by_role("button", name="Save").click()
    video_link = library.get_by_role("link", name="עצי AVL")
    expect(video_link).to_be_visible()

    create_folder(page, "Networks")
    choose_action(page, "עצי AVL", "Move to folder")
    page.get_by_role("combobox", name="Folder").select_option(label="Networks")
    page.get_by_role("button", name="Move", exact=True).click()
    expect(video_link).to_have_count(0)

    # The search looks in every folder, and says where the video is.
    page.get_by_role("searchbox").fill("עצי")
    page.keyboard.press("Enter")
    expect(library.get_by_role("listitem").filter(has_text="עצי AVL")).to_contain_text("Networks")

    choose_action(page, "עצי AVL", "Delete")
    page.get_by_role("button", name="Delete video").click()
    expect(page.get_by_text("עצי AVL was deleted")).to_be_visible()
    expect(video_link).to_have_count(0)
    assert not stored_file.exists()


def test_a_refused_upload_is_explained(page: Page, backend: RunningService, tmp_path: Path) -> None:
    """The server refuses it while the browser is still sending, and the reason has to arrive all the same."""
    large_video = tmp_path / "large.webm"
    large_video.write_bytes(LECTURE.read_bytes() + bytes(100_000_000))
    library = page.get_by_role("main")

    with unfinished_uploads(backend.base_url, count=4):
        library.get_by_role("button", name="Upload video").first.click()
        page.get_by_label("Video file").set_input_files(large_video)
        page.get_by_role("button", name="Upload", exact=True).click()

        expect(page.get_by_text("The server is busy with other uploads. Try again in a moment.")).to_be_visible()


def test_a_page_of_another_site_cannot_upload_a_video(page: Page, backend: RunningService) -> None:
    """The page sends a form straight to the backend, which has another address than the site.

    A browser sends such a form without asking the server first, so the server itself must refuse it.
    """
    with page.expect_response(f"{backend.base_url}/api/v1/videos") as refusal:
        page.evaluate(
            """async ({ address, header }) => {
                const form = new FormData()
                form.append('title', 'From another site')
                form.append('file', new File([new Uint8Array(header)], 'a.mp4', { type: 'video/mp4' }))
                await fetch(address, { method: 'POST', body: form, mode: 'no-cors' })
            }""",
            {"address": f"{backend.base_url}/api/v1/videos", "header": list(MP4_HEADER)},
        )

    assert refusal.value.status == 403
    _, _, found = get(backend.base_url, "/api/v1/videos?title=another")
    assert found["totalItems"] == 0
