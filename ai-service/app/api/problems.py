"""One shape for every error answer: RFC 9457 problem details, as in the backend.

The texts are fixed. An answer never repeats what the client sent, and neither an answer nor a log
line contains the text of a database error, because PostgreSQL quotes the refused row in it.
"""

import logging
from http import HTTPStatus

from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from pydantic import BaseModel
from sqlalchemy.exc import OperationalError, SQLAlchemyError
from sqlalchemy.exc import TimeoutError as PoolTimeoutError
from starlette.exceptions import HTTPException

logger = logging.getLogger(__name__)


class Problem(BaseModel):
    title: str
    status: int
    detail: str
    code: str


class ApiError(Exception):
    """An expected failure, with the answer it leads to."""

    def __init__(self, status: HTTPStatus, code: str, detail: str) -> None:
        super().__init__(code)
        self.status = status
        self.code = code
        self.detail = detail


def install_error_handlers(app: FastAPI) -> None:
    app.add_exception_handler(ApiError, _handle_api_error)
    app.add_exception_handler(RequestValidationError, _handle_invalid_request)
    app.add_exception_handler(HTTPException, _handle_http_error)
    app.add_exception_handler(SQLAlchemyError, _handle_database_error)
    app.add_exception_handler(Exception, _handle_unexpected_error)


def _problem(status: HTTPStatus, code: str, detail: str) -> JSONResponse:
    problem = Problem(title=status.phrase, status=status, detail=detail, code=code)
    return JSONResponse(problem.model_dump(), status_code=status, media_type="application/problem+json")


def _handle_api_error(_: Request, error: ApiError) -> JSONResponse:
    return _problem(error.status, error.code, error.detail)


def _handle_invalid_request(_: Request, __: RequestValidationError) -> JSONResponse:
    return _problem(HTTPStatus.BAD_REQUEST, "INVALID_REQUEST", "The request is not valid.")


def _handle_http_error(_: Request, error: HTTPException) -> JSONResponse:
    """Errors of the framework itself, such as an unknown address (404)."""
    status = HTTPStatus(error.status_code)
    return _problem(status, status.name, f"{status.phrase}.")


def _handle_database_error(_: Request, error: SQLAlchemyError) -> JSONResponse:
    sqlstate = getattr(getattr(error, "orig", None), "sqlstate", None)
    logger.error("Database error: %s, SQLSTATE %s", type(error).__name__, sqlstate)

    # No connection, a query that took too long, or no free connection in the pool: trying again may help.
    is_temporary = isinstance(error, OperationalError | PoolTimeoutError)
    if is_temporary:
        return _problem(
            HTTPStatus.SERVICE_UNAVAILABLE, "DATABASE_UNAVAILABLE", "The database is not available. Try again later."
        )
    return _internal_error()


def _handle_unexpected_error(_: Request, __: Exception) -> JSONResponse:
    """The framework logs the error itself, with its traceback."""
    return _internal_error()


def _internal_error() -> JSONResponse:
    return _problem(HTTPStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "An unexpected error occurred.")
