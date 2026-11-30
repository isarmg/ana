use std::{
    fs::{self, File},
    io::{self, Read, Write},
    path::{Path, PathBuf},
};

use ana_protocol::UploadPartSpec;
use thiserror::Error;

pub const MAX_PART_BYTES: usize = 64 * 1024 * 1024;
pub const MAX_CONTENT_PARTS: usize = 4096;

#[derive(Debug, Error)]
pub enum ContentError {
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("part size must be between 1 byte and 64 MiB")]
    InvalidPartSize,
    #[error("content exceeds the 4096-part budget")]
    TooManyParts,
}

#[derive(Debug, Clone)]
pub struct PreparedPart {
    pub spec: UploadPartSpec,
    pub path: PathBuf,
}

#[derive(Debug, Clone)]
pub struct PreparedContent {
    pub content_size: u64,
    pub content_blake3: String,
    pub parts: Vec<PreparedPart>,
}

/// Check a downloaded object before it is published to the device gallery.
/// A size or digest mismatch is ordinary invalid content, not an I/O failure.
pub fn verify_file_blake3(
    source: &Path,
    expected_size: u64,
    expected_blake3: &str,
) -> Result<bool, ContentError> {
    let mut input = File::open(source)?;
    let mut hasher = blake3::Hasher::new();
    let mut size = 0_u64;
    // Swift concurrency workers have small stacks; allocate the I/O buffer
    // directly on the heap when this verifier is called through the FFI.
    let mut buffer = vec![0_u8; 1024 * 1024];
    loop {
        let read = input.read(&mut buffer)?;
        if read == 0 {
            break;
        }
        if read as u64 > expected_size - size {
            return Ok(false);
        }
        hasher.update(&buffer[..read]);
        size += read as u64;
    }
    Ok(size == expected_size && hasher.finalize().to_hex().as_str() == expected_blake3)
}

/// Split an original media file into resumable plaintext parts.
///
/// Confidentiality in transit is provided by the deployment's HTTPS or VPN. The
/// bytes written here and reconstructed by the server are intentionally the
/// original media bytes so server-side browsing and processing remain possible.
pub fn prepare_file(
    source: &Path,
    output_dir: &Path,
    part_size: usize,
) -> Result<PreparedContent, ContentError> {
    if part_size == 0 || part_size > MAX_PART_BYTES {
        return Err(ContentError::InvalidPartSize);
    }
    let reader = File::open(source)?;
    let source_size = reader.metadata()?.len();
    prepare_reader(reader, source_size, output_dir, part_size)
}

fn prepare_reader(
    mut reader: impl Read,
    source_size: u64,
    output_dir: &Path,
    part_size: usize,
) -> Result<PreparedContent, ContentError> {
    if source_size.div_ceil(part_size as u64).max(1) > MAX_CONTENT_PARTS as u64 {
        return Err(ContentError::TooManyParts);
    }
    // Leave space to observe EOF without growing the buffer for a small file.
    let initial_len = source_size.saturating_add(1).min(part_size as u64) as usize;
    fs::create_dir_all(output_dir)?;
    let mut content_hasher = blake3::Hasher::new();
    let mut content_size = 0_u64;
    let mut parts = Vec::new();
    let mut buffer = Vec::new();

    for index in 0.. {
        if parts.len() == MAX_CONTENT_PARTS {
            let mut probe = [0];
            if reader.read(&mut probe)? != 0 {
                return Err(ContentError::TooManyParts);
            }
            break;
        }
        let mut filled = 0_usize;
        while filled < part_size {
            if filled == buffer.len() {
                // Metadata is only a sizing hint; observed bytes define part boundaries.
                let len = if buffer.is_empty() {
                    initial_len
                } else {
                    part_size
                };
                buffer
                    .try_reserve_exact(len - buffer.len())
                    .map_err(|_| io::Error::other("part allocation refused"))?;
                buffer.resize(len, 0_u8);
            }
            let read = reader.read(&mut buffer[filled..])?;
            if read == 0 {
                break;
            }
            filled += read;
        }
        if filled == 0 && index > 0 {
            break;
        }
        let bytes = &buffer[..filled];
        content_hasher.update(bytes);
        content_size += filled as u64;
        parts
            .try_reserve(1)
            .map_err(|_| std::io::Error::other("part metadata allocation refused"))?;
        let path = output_dir.join(format!("{index:08}.part"));
        let mut output = File::create(&path)?;
        output.write_all(bytes)?;
        output.sync_all()?;
        // At the first boundary the whole-content hasher also describes this part.
        let part_hash = if index == 0 {
            content_hasher.finalize()
        } else {
            blake3::hash(bytes)
        };
        parts.push(PreparedPart {
            spec: UploadPartSpec {
                index,
                size: filled as u64,
                blake3: part_hash.to_hex().to_string(),
            },
            path,
        });
        if filled < part_size {
            break;
        }
    }

    Ok(PreparedContent {
        content_size,
        content_blake3: content_hasher.finalize().to_hex().to_string(),
        parts,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn preparation_budgets_fail_before_creating_output() {
        let root = temporary("prepare-budgets");
        fs::create_dir(&root).unwrap();
        let source = root.join("source");
        let output = root.join("parts");
        for size in [0, MAX_PART_BYTES + 1, usize::MAX] {
            assert!(matches!(
                prepare_file(&source, &output, size),
                Err(ContentError::InvalidPartSize)
            ));
            assert!(!output.exists());
        }
        fs::write(&source, vec![1; MAX_CONTENT_PARTS + 1]).unwrap();
        assert!(matches!(
            prepare_file(&source, &output, 1),
            Err(ContentError::TooManyParts)
        ));
        assert!(!output.exists());
        fs::remove_dir_all(root).unwrap();
    }

    fn temporary(name: &str) -> PathBuf {
        std::env::temp_dir().join(format!(
            "ana-{name}-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ))
    }

    #[test]
    fn reconstructed_plaintext_parts_match_the_original() {
        let source = temporary("source");
        let parts_dir = temporary("parts");
        let downloaded = temporary("downloaded");
        let part_size = 2048;
        let fixture: Vec<_> = (0_u8..=250).cycle().take(2 * part_size + 1).collect();
        for size in [0, 1, part_size - 1, part_size, part_size + 1, fixture.len()] {
            let bytes = &fixture[..size];
            fs::write(&source, bytes).unwrap();
            let prepared = prepare_file(&source, &parts_dir, part_size).unwrap();
            assert_eq!(prepared.parts.len(), size.div_ceil(part_size).max(1));
            let mut object = File::create(&downloaded).unwrap();
            for (index, part) in prepared.parts.iter().enumerate() {
                let payload = fs::read(&part.path).unwrap();
                assert_eq!(part.spec.index as usize, index);
                assert_eq!(part.spec.size, payload.len() as u64);
                assert_eq!(part.spec.blake3, blake3::hash(&payload).to_hex().as_str());
                object.write_all(&payload).unwrap();
            }
            drop(object);
            assert!(verify_file_blake3(
                &downloaded,
                prepared.content_size,
                &prepared.content_blake3
            )
            .unwrap());
            assert_eq!(fs::read(&downloaded).unwrap(), bytes);
        }
        let _ = fs::remove_file(source);
        let _ = fs::remove_file(downloaded);
        let _ = fs::remove_dir_all(parts_dir);
    }

    #[test]
    fn inexact_source_size_preserves_part_boundaries() {
        let root = temporary("prepare-inexact-size");
        let bytes = b"first!!!second!!end";
        let part_size = 8;
        for hint in [0, 3, 64] {
            let prepared = prepare_reader(
                io::Cursor::new(bytes),
                hint,
                &root.join(hint.to_string()),
                part_size,
            )
            .unwrap();
            assert_eq!(prepared.content_size, bytes.len() as u64);
            assert_eq!(
                prepared.content_blake3,
                blake3::hash(bytes).to_hex().as_str()
            );
            assert_eq!(prepared.parts.len(), 3);
            for (part, expected) in prepared.parts.iter().zip(bytes.chunks(part_size)) {
                assert_eq!(part.spec.size, expected.len() as u64);
                assert_eq!(part.spec.blake3, blake3::hash(expected).to_hex().as_str());
                assert_eq!(fs::read(&part.path).unwrap(), expected);
            }
        }
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn downloaded_file_verification_checks_bytes_as_well_as_length() {
        let downloaded = temporary("verify");
        fs::write(&downloaded, b"expected").unwrap();
        let hash = blake3::hash(b"expected").to_hex().to_string();
        assert!(verify_file_blake3(&downloaded, 8, &hash).unwrap());
        fs::write(&downloaded, b"modified").unwrap();
        assert!(!verify_file_blake3(&downloaded, 8, &hash).unwrap());
        assert!(!verify_file_blake3(&downloaded, 7, &hash).unwrap());
        fs::remove_file(&downloaded).unwrap();
        assert!(matches!(
            verify_file_blake3(&downloaded, 8, &hash),
            Err(ContentError::Io(_))
        ));
    }

    #[test]
    fn downloaded_file_verification_runs_on_a_small_stack() {
        let downloaded = temporary("verify-small-stack");
        let bytes = b"downloaded media";
        fs::write(&downloaded, bytes).unwrap();
        let source = downloaded.clone();
        let hash = blake3::hash(bytes).to_hex().to_string();
        let verified = std::thread::Builder::new()
            .stack_size(256 * 1024)
            .spawn(move || verify_file_blake3(&source, bytes.len() as u64, &hash))
            .unwrap()
            .join()
            .unwrap()
            .unwrap();
        assert!(verified);
        fs::remove_file(downloaded).unwrap();
    }
}
