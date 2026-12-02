import Foundation

/// Credential-bearing requests never follow redirects, including login and image requests.
class NoRedirectDelegate: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) { completionHandler(nil) }
}
enum SecureSession {
    static let shared = make()

    static func make(configuration: URLSessionConfiguration = .ephemeral) -> URLSession {
        URLSession(configuration: configuration, delegate: NoRedirectDelegate(), delegateQueue: nil)
    }

    static func resolve(_ path: String, base: URL) throws -> URL {
        guard let url = URL(string: path, relativeTo: base)?.absoluteURL,
            AccountLogin.sameOrigin(base, url), url.user == nil, url.password == nil else {
            throw RemoteLibraryError.invalidURL
        }
        return url
    }
}
