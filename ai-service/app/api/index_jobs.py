"""The internal job API, called only by the backend (docs/ARCHITECTURE.md, Section 11.2)."""

from http import HTTPStatus
from typing import Annotated, Self
from uuid import UUID

from fastapi import APIRouter, Depends
from pydantic import BaseModel, ConfigDict, model_validator
from pydantic.alias_generators import to_camel

from app.api.dependencies import get_index_job_intake
from app.api.problems import ApiError, Problem
from app.jobs.index_job import IndexJob, JobStatus
from app.jobs.intake import IndexJobIntake, JobConflictError

VIDEO_FILE_EXTENSIONS = ("mp4", "webm")

router = APIRouter(
    prefix="/v1/index-jobs", tags=["index jobs"], responses={"4XX": {"model": Problem}, 503: {"model": Problem}}
)

Intake = Annotated[IndexJobIntake, Depends(get_index_job_intake)]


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
def get_job(job_id: UUID, intake: Intake) -> IndexJobResponse:
    job = intake.find(job_id)
    if job is None:
        raise ApiError(HTTPStatus.NOT_FOUND, "JOB_NOT_FOUND", "There is no job with this id.")
    return _to_response(job)


def _to_response(job: IndexJob) -> IndexJobResponse:
    return IndexJobResponse(
        job_id=job.id,
        status=job.status,
        current_step=job.current_step,
        duration_ms=job.duration_ms,
        error=job.error_message,
    )
