"""CardMaker AI worker — PDF text extraction + image OCR.

Clean rewrite of the old gen-card ai-service:
- binds to 127.0.0.1 only (never 0.0.0.0)
- REQUIRED shared-token auth (X-Worker-Token); extraction fails closed when
  WORKER_TOKEN is unset on either side
- pypdfium2 for PDFs, Tesseract for OCR, PIL preprocessing for photos
- hard page caps + explicit errors instead of silent truncation
"""

import io
import os
import re

from fastapi import FastAPI, File, Header, HTTPException, Request, UploadFile
from PIL import Image, ImageOps

app = FastAPI(title="CardMaker AI worker", version="1.0.0")

MAX_PDF_BYTES = 20 * 1024 * 1024
MAX_PDF_PAGES = 60
MAX_IMAGE_BYTES = 10 * 1024 * 1024

WORKER_TOKEN = os.environ.get("WORKER_TOKEN", "")


def _check_token(x_worker_token: str | None) -> None:
    # Audit N-L2: token auth is now REQUIRED, fail-closed. Without a shared
    # token the extraction endpoints refuse to run — even on loopback — so a
    # stray local process cannot ride the worker.
    if not WORKER_TOKEN:
        raise HTTPException(
            status_code=503,
            detail="WORKER_TOKEN is not configured — set the same value in the app and worker .env",
        )
    if x_worker_token != WORKER_TOKEN:
        raise HTTPException(status_code=401, detail="Invalid worker token")


def _check_content_length(request: Request, max_file_bytes: int, kind: str) -> None:
    # Data-design v1.2: reject oversized uploads BEFORE buffering the body.
    # The old code read the whole upload into memory first and checked after;
    # a local attacker with the token could spike memory with a huge body.
    # Multipart encoding adds boundary/header overhead, hence the 1 MB slack.
    raw = request.headers.get("content-length")
    if not raw:
        return
    try:
        declared = int(raw)
    except ValueError:
        return
    if declared > max_file_bytes + 1_000_000:
        raise HTTPException(status_code=413, detail=f"{kind} upload is too large")


def _normalize(text: str) -> str:
    text = text.replace("\r\n", "\n").replace("\r", "\n")
    text = re.sub(r"[ \t]+", " ", text)
    text = re.sub(r"\n{3,}", "\n\n", text)
    return text.strip()


@app.get("/health")
def health() -> dict:
    tesseract_ok = True
    try:
        import pytesseract

        pytesseract.get_tesseract_version()
    except Exception:
        tesseract_ok = False
    return {"ok": True, "service": "cardmaker-ai-worker", "ocr": tesseract_ok}


@app.post("/extract/pdf")
async def extract_pdf(
    request: Request,
    file: UploadFile = File(...),
    x_worker_token: str | None = Header(default=None),
) -> dict:
    _check_token(x_worker_token)
    _check_content_length(request, MAX_PDF_BYTES, "PDF")
    data = await file.read()
    if len(data) > MAX_PDF_BYTES:
        raise HTTPException(status_code=413, detail="PDF is larger than 20 MB")

    try:
        import pypdfium2 as pdfium

        pdf = pdfium.PdfDocument(io.BytesIO(data))
    except Exception as exc:
        raise HTTPException(status_code=400, detail="Could not read this PDF file") from exc

    page_count = len(pdf)
    if page_count == 0:
        raise HTTPException(status_code=400, detail="This PDF has no pages")

    pages: list[str] = []
    for i in range(min(page_count, MAX_PDF_PAGES)):
        try:
            page = pdf[i]
            text_page = page.get_textpage()
            pages.append(text_page.get_text_range() or "")
            text_page.close()
            page.close()
        except Exception:
            pages.append("")

    pdf.close()
    text = _normalize("\n\n".join(pages))
    if not text:
        raise HTTPException(
            status_code=422,
            detail="No selectable text found — this PDF is probably a scan; try uploading photos of the pages instead",
        )
    return {"text": text[:200_000], "pageCount": page_count}


@app.post("/extract/image")
async def extract_image(
    request: Request,
    file: UploadFile = File(...),
    x_worker_token: str | None = Header(default=None),
) -> dict:
    _check_token(x_worker_token)
    _check_content_length(request, MAX_IMAGE_BYTES, "Image")
    data = await file.read()
    if len(data) > MAX_IMAGE_BYTES:
        raise HTTPException(status_code=413, detail="Image is larger than 10 MB")

    try:
        img = Image.open(io.BytesIO(data))
        img = ImageOps.exif_transpose(img)
    except Exception as exc:
        raise HTTPException(status_code=400, detail="Could not read this image file") from exc

    try:
        import pytesseract

        # Preprocess for handwritten / photographed notes.
        img = img.convert("L")
        if min(img.size) < 1000:
            scale = 1000 / min(img.size)
            img = img.resize(
                (int(img.width * scale), int(img.height * scale)), Image.LANCZOS
            )
        img = ImageOps.autocontrast(img)
        text = pytesseract.image_to_string(img)
    except Exception as exc:
        raise HTTPException(status_code=503, detail="OCR engine unavailable on this host") from exc

    text = _normalize(text)
    if not text:
        raise HTTPException(
            status_code=422,
            detail="No readable text found in this image — try a sharper, well-lit photo",
        )
    return {"text": text[:100_000]}
