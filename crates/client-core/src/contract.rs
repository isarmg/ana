//! Current mobile identity, queue records, and their validation.

use crate::{database::OpenStage, StagingError};
use ana_protocol::{parse_upload_operation, CreateUploadRequest};
use serde::{Deserialize, Serialize};
use std::{
    io::{self, Write},
    path::Path,
};
use thiserror::Error;
use uuid::Uuid;

/// Accounts for a serialized JSON row and its array separator without copying the row.
pub(crate) struct JsonRowBudget(usize);

impl JsonRowBudget {
    pub(crate) const fn new(bytes: usize) -> Self {
        Self(bytes)
    }

    pub(crate) fn take(&mut self, row: &serde_json::Value) -> bool {
        let mut remaining = Self(self.0);
        if serde_json::to_writer(&mut remaining, row).is_err() || remaining.write_all(b",").is_err()
        {
            return false;
        }
        self.0 = remaining.0;
        true
    }
}

impl Write for JsonRowBudget {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        self.0 = self
            .0
            .checked_sub(bytes.len())
            .ok_or(io::ErrorKind::WriteZero)?;
        Ok(bytes.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

#[derive(Debug, Error)]
pub enum ClientError {
    #[error("database error: {0}")]
    Database(#[from] sqlx::Error),
    #[error("serialization error: {0}")]
    Serialization(#[from] serde_json::Error),
    #[error("content preparation error: {0}")]
    Content(#[from] ana_crypto::ContentError),
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("client database is not exactly current: {0}")]
    CurrentState(#[from] anyhow::Error),
    #[error("client state requires recovery after an interrupted operation")]
    StateLockPoisoned,
    #[error("job not found")]
    NotFound,
    #[error("invalid media kind: {0}")]
    InvalidMediaKind(String),
    #[error("invalid current mobile contract: {0}")]
    InvalidContract(String),
    #[error("unsafe staging state: {0}")]
    Staging(#[from] StagingError),
}

impl ClientError {
    /// Reviewed static diagnostics only; internal paths, SQL and content are not exposed.
    pub fn public_open_message(&self) -> &'static str {
        if let Self::CurrentState(error) = self {
            if let Some(stage) = error.downcast_ref::<OpenStage>() {
                return stage.public_message();
            }
        }
        "ANA-DB-OPEN：无法读取本地备份记录"
    }
}

pub const MOBILE_PRODUCT: &str = "ana";
pub const MOBILE_APPLICATION_VERSION: &str = "1.0.0";
pub const MOBILE_REVISION: u32 = 1;
pub const MOBILE_STATE_EPOCH: &str = "ana-mobile-v1";
pub const MOBILE_DATABASE_FILENAME: &str = "client-v1.sqlite";
pub const MOBILE_STAGING_DIRECTORY: &str = "backup-staging-v1";

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct ClientConfig {
    pub product: String,
    pub application_version: String,
    pub revision: u32,
    pub state_epoch: String,
    pub part_size: usize,
}

impl ClientConfig {
    pub(crate) fn validate(&self) -> Result<(), ClientError> {
        validate_contract(
            &self.product,
            &self.application_version,
            self.revision,
            &self.state_epoch,
        )?;
        if self.part_size == 0 || self.part_size > ana_crypto::MAX_PART_BYTES {
            return Err(ClientError::InvalidContract(
                "part_size must be between 1 byte and 64 MiB".to_owned(),
            ));
        }
        Ok(())
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct EnqueueResource {
    pub product: String,
    pub application_version: String,
    pub revision: u32,
    pub state_epoch: String,
    pub source_asset_id: String,
    pub source_resource_id: String,
    pub media_kind: String,
    pub role: String,
    pub file_path: String,
    pub filename: String,
    pub mime_type: String,
    pub source_created_at_ms: i64,
    pub modified_ms: i64,
    pub source_size: u64,
    pub metadata_json: Option<String>,
    pub remove_source_after_prepare: bool,
    pub batch_id: Option<String>,
    pub batch_item_id: Option<String>,
}

impl EnqueueResource {
    pub(crate) fn validate(&self) -> Result<(), ClientError> {
        validate_contract(
            &self.product,
            &self.application_version,
            self.revision,
            &self.state_epoch,
        )
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct LocalPart {
    pub index: u32,
    pub path: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct PreparedJob {
    pub product: String,
    pub application_version: String,
    pub revision: u32,
    pub state_epoch: String,
    pub job_id: String,
    pub generation_id: String,
    pub request: CreateUploadRequest,
    pub local_parts: Vec<LocalPart>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(deny_unknown_fields)]
pub struct ClientStats {
    pub discovered: u64,
    pub ready: u64,
    pub uploading: u64,
    pub complete: u64,
    pub retry_wait: u64,
    pub failed: u64,
}

pub(crate) fn validate_contract(
    product: &str,
    application_version: &str,
    revision: u32,
    state_epoch: &str,
) -> Result<(), ClientError> {
    if product != MOBILE_PRODUCT {
        return Err(ClientError::InvalidContract(format!(
            "product must be {MOBILE_PRODUCT}"
        )));
    }
    if application_version != MOBILE_APPLICATION_VERSION {
        return Err(ClientError::InvalidContract(format!(
            "application_version must be {MOBILE_APPLICATION_VERSION}"
        )));
    }
    if revision != MOBILE_REVISION {
        return Err(ClientError::InvalidContract(format!(
            "revision must be {MOBILE_REVISION}"
        )));
    }
    if state_epoch != MOBILE_STATE_EPOCH {
        return Err(ClientError::InvalidContract(format!(
            "state_epoch must be {MOBILE_STATE_EPOCH}"
        )));
    }
    Ok(())
}

impl PreparedJob {
    pub(crate) fn from_queue_row(job_id: &str, manifest: &str) -> Result<Self, ClientError> {
        let prepared: Self = serde_json::from_str(manifest)?;
        prepared.validate()?;
        if prepared.job_id != job_id {
            return Err(ClientError::InvalidContract(
                "prepared job identity does not match its queue row".into(),
            ));
        }
        Ok(prepared)
    }

    pub(crate) fn validate(&self) -> Result<(), ClientError> {
        validate_contract(
            &self.product,
            &self.application_version,
            self.revision,
            &self.state_epoch,
        )?;
        Uuid::parse_str(&self.job_id)
            .map_err(|_| ClientError::InvalidContract("job_id must be a UUID".to_owned()))?;
        parse_upload_operation(&self.generation_id).ok_or_else(|| {
            ClientError::InvalidContract("generation_id must be a non-nil UUID".to_owned())
        })?;
        for part in &self.local_parts {
            let path = Path::new(&part.path);
            let parent = path.parent().ok_or_else(|| {
                ClientError::InvalidContract("part path has no generation directory".to_owned())
            })?;
            if parent.file_name().and_then(|v| v.to_str()) != Some(&self.generation_id)
                || parent
                    .parent()
                    .and_then(Path::file_name)
                    .and_then(|v| v.to_str())
                    != Some(&self.job_id)
                || parent
                    .parent()
                    .and_then(Path::parent)
                    .and_then(Path::file_name)
                    .and_then(|v| v.to_str())
                    != Some(MOBILE_STAGING_DIRECTORY)
            {
                return Err(ClientError::InvalidContract(
                    "part path is outside its staging generation".to_owned(),
                ));
            }
        }
        Ok(())
    }
}
