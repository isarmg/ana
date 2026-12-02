//! Preparation, validation and cleanup of an upload's staged generation.

use super::{now_ms, PreparationSource};
use crate::{
    database::connection::params,
    platform::fs_safety::{
        bounded_directory_inventory, remove_staged_parts, sync_directory, sync_file_and_parent,
        InventoryLimits, PrivateDirectory, RelativePath,
    },
    Client, ClientError, LocalPart, PreparedJob, MOBILE_APPLICATION_VERSION, MOBILE_PRODUCT,
    MOBILE_REVISION, MOBILE_STAGING_DIRECTORY, MOBILE_STATE_EPOCH,
};
use ana_crypto::prepare_file;
use ana_protocol::{CreateUploadRequest, MediaKind, StorageEncoding};
use std::{fs, path::Path};
use uuid::Uuid;

impl Client {
    pub(super) fn prepare_job(
        &self,
        job_id: &str,
        input: PreparationSource,
        source_size: u64,
        staging_root: &Path,
    ) -> Result<PreparedJob, ClientError> {
        let media_kind = match input.media_kind.as_str() {
            "photo" => MediaKind::Photo,
            "video" => MediaKind::Video,
            "other" => MediaKind::Other,
            value => return Err(ClientError::InvalidMediaKind(value.to_owned())),
        };
        let metadata = input
            .metadata_json
            .as_deref()
            .map(serde_json::from_str::<serde_json::Value>)
            .transpose()?
            // An explicit null and absent metadata have the same wire form.
            .filter(|metadata| !metadata.is_null());
        // A lost cache must not turn a retry of an existing operation into a
        // fresh server upload. Keep the old intent until reconstruction commits.
        let previous: Option<PreparedJob> = {
            let mut connection = self.lock_connection()?;
            let json: Option<String> = connection.query_row(
                "SELECT prepared_json FROM jobs WHERE id=?1",
                params![job_id],
                |row| row.get(0),
            )?;
            json.as_deref()
                .map(|manifest| PreparedJob::from_queue_row(job_id, manifest))
                .transpose()?
        };
        let part_size = previous
            .as_ref()
            // A changed length cannot reproduce the old request. In particular,
            // do not split a large replacement using an old empty/small part.
            .filter(|job| job.request.content_size == source_size)
            .and_then(|job| job.request.parts.first())
            .map(|part| usize::try_from(part.size.max(1)))
            .transpose()
            .map_err(|_| ClientError::InvalidContract("prepared part size is out of range".into()))?
            .unwrap_or(self.config.part_size);
        let staging = PrivateDirectory::create(staging_root)?;
        if staging.path().to_str().is_none() {
            return Err(std::io::Error::other("staging directory path is not UTF-8").into());
        }
        let mut generation_id = Uuid::new_v4().to_string();
        let relative_generation = RelativePath::new(Path::new(job_id).join(&generation_id))?;
        let output_dir = staging.resolve(&relative_generation);
        let mut content = prepare_file(Path::new(&input.file_path), &output_dir, part_size)
            .inspect_err(|_| {
                // A failed write can leave large partial files in this new generation.
                let _ = remove_staging_generation(&output_dir);
            })?;
        let request = CreateUploadRequest {
            source_asset_id: input.source_asset_id,
            source_resource_id: input.source_resource_id,
            media_kind,
            role: input.role,
            filename: input.filename,
            mime_type: input.mime_type,
            source_created_at_ms: input.source_created_at_ms,
            storage_encoding: StorageEncoding::PlainV1,
            content_size: content.content_size,
            content_blake3: content.content_blake3,
            metadata,
            parts: content.parts.iter().map(|part| part.spec.clone()).collect(),
        };
        for part in &content.parts {
            sync_file_and_parent(&part.path)?;
        }
        if let Some(previous) = previous.filter(|previous| previous.request == request) {
            // Only publish identical bytes under the original operation UUID.
            // Stage elsewhere first; a crash must never truncate surviving parts.
            let original_dir = staging.resolve(&RelativePath::new(
                Path::new(job_id).join(&previous.generation_id),
            )?);
            match fs::create_dir(&original_dir) {
                Ok(()) => {}
                Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => {}
                Err(error) => return Err(error.into()),
            }
            let metadata = fs::symlink_metadata(&original_dir)?;
            if !metadata.is_dir() || metadata.file_type().is_symlink() {
                return Err(ClientError::InvalidContract(
                    "unsafe original staging generation".into(),
                ));
            }
            for part in &mut content.parts {
                let destination = original_dir.join(format!("{:08}.part", part.spec.index));
                fs::rename(&part.path, &destination)?;
                part.path = destination;
            }
            sync_directory(&original_dir)?;
            generation_id = previous.generation_id;
        }
        // Persist the generation's directory entry before the database points to it.
        sync_directory(&staging.path().join(job_id))?;
        staging.sync()?;
        let prepared = PreparedJob {
            product: MOBILE_PRODUCT.to_owned(),
            application_version: MOBILE_APPLICATION_VERSION.to_owned(),
            revision: MOBILE_REVISION,
            state_epoch: MOBILE_STATE_EPOCH.to_owned(),
            job_id: job_id.to_owned(),
            generation_id: generation_id.clone(),
            request,
            local_parts: content
                .parts
                .iter()
                .map(|part| LocalPart {
                    index: part.spec.index,
                    path: part.path.to_string_lossy().into_owned(),
                })
                .collect(),
        };
        let prepared_json = serde_json::to_string(&prepared)?;
        let mut connection = self.lock_connection()?;
        connection.execute(
            "UPDATE jobs SET state = 'ready', prepared_json = ?2, error = NULL, updated_at_ms = ?3 WHERE id = ?1",
            params![job_id, prepared_json, now_ms()],
        )?;
        drop(connection);
        // The prepared job is durable. A failed cleanup stays eligible for a
        // later sweep and must not put the job back into retry_wait.
        let _ = gc_staging_generations(staging.path(), job_id, &generation_id);
        if input.remove_source_after_prepare {
            let _ = remove_staging_source(Path::new(&input.file_path), Some(staging.path()));
        }
        Ok(prepared)
    }
}

impl PreparedJob {
    fn parts_match_generation(&self, generation: &Path) -> bool {
        !self.local_parts.is_empty()
            && self.local_parts.len() == self.request.parts.len()
            && self
                .local_parts
                .iter()
                .zip(&self.request.parts)
                .all(|(local, specification)| {
                    local.index == specification.index
                        && Path::new(&local.path)
                            == generation.join(format!("{:08}.part", local.index))
                })
    }

    fn staging_root(&self) -> Option<&Path> {
        let root = self
            .local_parts
            .first()
            .and_then(|part| Path::new(&part.path).ancestors().nth(3))?;
        root.is_absolute().then_some(root)
    }

    pub(super) fn has_remaining_staging(&self) -> bool {
        self.staging_root().is_some_and(|root| {
            let generation = root.join(&self.job_id).join(&self.generation_id);
            fs::symlink_metadata(generation).is_ok_and(|metadata| metadata.is_dir())
        })
    }

    pub(crate) fn cleanup_staging(&self) {
        let Some(root) = self.staging_root() else {
            return;
        };
        let generation = root.join(&self.job_id).join(&self.generation_id);
        if self.parts_match_generation(&generation) {
            let _ = remove_staged_parts(
                root,
                &self.job_id,
                &self.generation_id,
                self.local_parts.iter().map(|part| part.index),
            );
        }
    }
}

fn gc_staging_generations(
    staging_root: &Path,
    job_id: &str,
    active_generation: &str,
) -> Result<(), ClientError> {
    let job = RelativePath::new(job_id)?;
    let job_directory = staging_root.join(job.as_path());
    for entry in fs::read_dir(&job_directory)? {
        let entry = entry?;
        if entry.file_name().to_str() == Some(active_generation) {
            continue;
        }
        remove_staging_generation(&entry.path())?;
    }
    sync_directory(&job_directory)?;
    sync_directory(staging_root)?;
    Ok(())
}

fn remove_staging_generation(path: &Path) -> Result<(), ClientError> {
    bounded_directory_inventory(
        path,
        InventoryLimits {
            max_entries: 100_000,
            max_total_bytes: 1 << 40,
        },
    )?;
    fs::remove_dir_all(path)?;
    Ok(())
}

pub(super) fn prepared_parts_available(prepared: &PreparedJob, staging_root: &Path) -> bool {
    let generation = staging_root
        .join(&prepared.job_id)
        .join(&prepared.generation_id);
    prepared.parts_match_generation(&generation)
        && prepared
            .local_parts
            .iter()
            .zip(&prepared.request.parts)
            .all(|(local, specification)| {
                fs::symlink_metadata(&local.path).is_ok_and(|metadata| {
                    metadata.is_file()
                        && !metadata.file_type().is_symlink()
                        && metadata.len() == specification.size
                })
            })
}

pub(super) fn remove_staging_source(
    path: &Path,
    expected_root: Option<&Path>,
) -> Result<(), ClientError> {
    let Some(sources) = path.parent() else {
        return Ok(());
    };
    let Some(staging) = sources.parent() else {
        return Ok(());
    };
    if sources.file_name().and_then(|value| value.to_str()) != Some("sources")
        || staging.file_name().and_then(|value| value.to_str()) != Some(MOBILE_STAGING_DIRECTORY)
        || expected_root.is_some_and(|root| root != staging)
    {
        return Ok(());
    }
    if [sources, staging].into_iter().any(|directory| {
        !fs::symlink_metadata(directory)
            .is_ok_and(|metadata| metadata.is_dir() && !metadata.file_type().is_symlink())
    }) {
        return Ok(());
    }
    if fs::symlink_metadata(path)
        .is_ok_and(|metadata| metadata.is_file() && !metadata.file_type().is_symlink())
    {
        fs::remove_file(path)?;
    }
    Ok(())
}
