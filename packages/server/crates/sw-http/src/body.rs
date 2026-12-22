//! `readJson` extractor: any parse failure is `400 invalid_json`.

use std::error::Error;

use axum::extract::{FromRequest, Request};
use axum::http::{header, HeaderMap, StatusCode};
use sw_core::HttpError;

use crate::error::ApiError;

pub struct JsonBody<T>(pub T);

/// Bodies the worker read with `request.json()`; larger is a client bug.
const MAX_JSON_BODY: usize = 64 * 1024 * 1024;

impl<S, T> FromRequest<S> for JsonBody<T>
where
    S: Send + Sync,
    T: serde::de::DeserializeOwned,
{
    type Rejection = ApiError;

    async fn from_request(req: Request, _state: &S) -> Result<Self, Self::Rejection> {
        let path = req.uri().path().to_string();
        let content_length = header_text(req.headers(), header::CONTENT_LENGTH.as_str());
        let content_encoding = header_text(req.headers(), header::CONTENT_ENCODING.as_str());
        let bytes = match axum::body::to_bytes(req.into_body(), MAX_JSON_BODY).await {
            Ok(bytes) => bytes,
            // Cut off mid-upload, or over MAX_JSON_BODY.
            Err(error) => {
                tracing::warn!(
                    path,
                    content_length,
                    content_encoding,
                    detail = %error_chain(&error),
                    "SharedWorld request body could not be read"
                );
                return Err(invalid_json());
            }
        };
        serde_json::from_slice::<T>(&bytes).map(JsonBody).map_err(|error| {
            tracing::warn!(
                path,
                content_length,
                content_encoding,
                body_bytes = bytes.len(),
                detail = %redact_quoted(&error.to_string()),
                "SharedWorld request body is not the expected JSON"
            );
            invalid_json()
        })
    }
}

fn invalid_json() -> ApiError {
    ApiError(HttpError::new(
        StatusCode::BAD_REQUEST.as_u16(),
        "invalid_json",
        "Request body must be valid JSON.",
    ))
}

fn header_text(headers: &HeaderMap, name: &str) -> Option<String> {
    headers.get(name).and_then(|value| value.to_str().ok()).map(str::to_string)
}

fn error_chain(error: &dyn Error) -> String {
    let mut text = error.to_string();
    let mut source = error.source();
    while let Some(cause) = source {
        text.push_str(": ");
        text.push_str(&cause.to_string());
        source = cause.source();
    }
    text
}

/// serde_json quotes the offending string value in type errors; it can be a
/// player's file name or a token, so only the shape of the error is logged.
fn redact_quoted(message: &str) -> String {
    match (message.find('"'), message.rfind('"')) {
        (Some(start), Some(end)) if start < end => {
            format!("{}\"...\"{}", &message[..start], &message[end + 1..])
        }
        _ => message.to_string(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn logged_parse_errors_keep_the_position_but_not_the_value() {
        let error = serde_json::from_str::<i64>(r#""my \"secret\" world""#).unwrap_err();
        let detail = redact_quoted(&error.to_string());
        assert!(!detail.contains("secret"), "{detail}");
        assert!(detail.starts_with("invalid type: string \"...\", expected i64 at line 1"), "{detail}");

        let error = serde_json::from_str::<Vec<i64>>("[1, 2").unwrap_err();
        assert_eq!(redact_quoted(&error.to_string()), "EOF while parsing a list at line 1 column 5");
    }
}
