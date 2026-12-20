from sqlalchemy import MetaData
from sqlalchemy.orm import DeclarativeBase

DB_SCHEMA = "retrieval"


class Base(DeclarativeBase):
    """Declarative base for all ORM models of this service.

    Every table is explicitly qualified with the retrieval schema. Tables are created and
    changed only by Alembic migrations, never automatically by SQLAlchemy.
    """

    metadata = MetaData(schema=DB_SCHEMA)
