import Foundation

struct CloudGalleryQuery: Equatable {
    let discovery: PhotoDiscovery
    let filters: CloudFilters
    let album: UUID?
    let favorite: Bool
    let trash: Bool
}

struct CloudGalleryPageScope: Equatable {
    let generation: Int
    let query: CloudGalleryQuery
}
