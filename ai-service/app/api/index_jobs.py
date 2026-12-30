"""The internal job API, called only by the backend (docs/ARCHITECTURE.md, Section 11.2)."""

from http import HTTPStatus
from typing import Annotated, Self
from uuid import UUID

from fastapi import APIRouter, Depends, Response
from pydantic import BaseModel, ConfigDict, model_validator
from pydantic.alias_generators import to_camel

from app.api.dependencies import get_index_job_intake, get_index_job_reader
from app.api.problems import ApiError, Problem
from app.jobs.index_job import IndexJob, JobStatus
from app.jobs.intake import IndexJobIntake, JobConflictError
from app.jobs.job_reader import IndexJobReader, JobState, UnknownJobError

VIDEO_FILE_EXTENSIONS = ("mp4", "webm")
JPEG_MEDIA_TYPE = "image/jpeg"

router = APIRouter(
    prefix="/v1/index-jobs", tags=["index jobs"], responses={"4XX": {"model": Problem}, 503: {"model": Problem}}
)

Intake = Annotated[IndexJobIntake, Depends(get_index_job_intake)]
Reader = Annotated[IndexJobReader, Depends(get_index_job_reader)]


class IndexJobRequest(BaseModel):
    model_config = ConfigDict(alias_generator=to_camel, extra="forbid")

    job_id: UUID
    video_id: UUID
    storage_key: str

    @model_validator(mode="after")
    def _file_must_belong_to_the_video(self) -> Self:
        """Only the exact names the backend generates are accepted, so no other file can be reached."""
        allowed_keys = [f"videos/{self.video_id}.{extension}" for extension in VIDEO_FILE_EXTENSIONS]
        if self.storage_key not in allowed_keys:
            raise ValueError("the storage key does not belong to the video")
        return self


class IndexJobResponse(BaseModel):
    model_config = ConfigDict(alias_generator=to_camel, validate_by_name=True)

    job_id: UUID
    status: JobStatus
    current_step: str | None
    duration_ms: int | None
    error: str | None


class IndexJobStateResponse(IndexJobResponse):
    """What a question about a job tells in addition: whose job it is, and if there is a picture."""

    video_id: UUID
    has_thumbnail: bool


@router.post("", status_code=HTTPStatus.ACCEPTED, responses={409: {"model": Problem}})
def accept_job(request: IndexJobRequest, intake: Intake) -> IndexJobResponse:
    """Stores the job before answering. Sending the same job again returns its present state."""
    try:
        job = intake.accept(request.job_id, request.video_id, request.storage_key)
    except JobConflictError as conflict:
        raise ApiError(
            HTTPStatus.CONFLICT, "JOB_CONFLICT", "This job id is already used for another video."
        ) from conflict
    return _to_response(job)


@router.get("/{job_id}", responses={404: {"model": Problem}})
def get_job(job_id: UUID, reader: Reader) -> IndexJobStateResponse:
    try:
        return _to_state_response(reader.read_state(job_id))
    except UnknownJobError as error:
        raise _job_not_found() from error


@router.get(
    "/{job_id}/thumbnail",
    # Without this, the documentation would promise JSON.
    response_class=Response,
    responses={200: {"content": {JPEG_MEDIA_TYPE: {}}}, 404: {"model": Problem}},
)
def get_thumbnail(job_id: UUID, reader: Reader) -> Response:
    """The picture that was chosen for the video, as a JPEG of at most 1,000,000 bytes."""
    try:
        jpeg = reader.read_thumbnail(job_id)
    except UnknownJobError as error:
        raise _job_not_found() from error
    if jpeg is None:
        raise ApiError(HTTPStatus.NOT_FOUND, "THUMBNAIL_NOT_AVAILABLE", "This job has no thumbnail.")
    return Response(jpeg, media_type=JPEG_MEDIA_TYPE)


def _job_not_found() -> ApiError:
    return ApiError(HTTPStatus.NOT_FOUND, "JOB_NOT_FOUND", "There is no job with this id.")


def _to_response(job: IndexJob) -> IndexJobResponse:
    return IndexJobResponse(
        job_id=job.id,
        status=job.status,
        current_step=job.current_step,
        duration_ms=job.duration_ms,
        error=job.error_message,
    )


def _to_state_response(state: JobState) -> IndexJobStateResponse:
    return IndexJobStateResponse(
        **_to_response(state.job).model_dump(),
        video_id=state.job.video_id,
        has_thumbnail=state.has_thumbnail,
    )
