//! Ana's persistent mobile backup queue and local gallery.

#[cfg(not(unix))]
compile_error!("Ana client core requires a Unix target (Android or iOS for the app)");

mod contract;
mod database;
mod gallery;
mod platform;
mod queue;
mod transfers;

pub use ana_protocol::UPLOAD_OPERATION_HEADER;
pub use contract::{
    ClientConfig, ClientError, ClientStats, EnqueueResource, LocalPart, PreparedJob,
    MOBILE_APPLICATION_VERSION, MOBILE_DATABASE_FILENAME, MOBILE_PRODUCT, MOBILE_REVISION,
    MOBILE_STAGING_DIRECTORY, MOBILE_STATE_EPOCH,
};
pub use gallery::GalleryCommand;
pub use platform::fs_safety::Error as StagingError;
pub use transfers::{TransferCommand, TransferRequest};

use database::connection::{params, Connection};
use std::{
    path::Path,
    sync::{Mutex, MutexGuard},
};
use uuid::Uuid;

pub struct Client {
    connection: Mutex<Connection>,
    config: ClientConfig,
    presentation_epoch: Uuid,
}

impl Client {
    fn lock_connection(&self) -> Result<MutexGuard<'_, Connection>, ClientError> {
        self.connection
            .lock()
            .map_err(|_| ClientError::StateLockPoisoned)
    }

    fn read_revision(&self, connection: &mut Connection) -> Result<String, ClientError> {
        let (changes, data_version): (i64, i64) = connection.query_row(
            "SELECT total_changes(), data_version FROM pragma_data_version",
            params![],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )?;
        Ok(format!(
            "{}:{changes}:{data_version}",
            self.presentation_epoch
        ))
    }

    pub fn open(path: impl AsRef<Path>, config: ClientConfig) -> Result<Self, ClientError> {
        // Contract validation deliberately precedes every filesystem or SQLite
        // operation, so any non-current payload is a zero-write rejection.
        config.validate()?;
        let mut connection = database::open_current(path.as_ref())?;
        queue::recover_uploads(&mut connection)?;
        Ok(Self {
            connection: Mutex::new(connection),
            config,
            presentation_epoch: Uuid::new_v4(),
        })
    }
}

#[cfg(test)]
#[path = "tests.rs"]
mod tests;
