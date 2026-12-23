import Foundation
import Security

/// One item in the Keychain. It never leaves this phone, not even in a backup.
struct Keychain {
  let name: String

  private var item: [CFString: Any] {
    [
      kSecClass: kSecClassGenericPassword, kSecAttrService: "dev.tippi.mobile",
      kSecAttrAccount: name,
    ]
  }

  /// Returns nil if nothing was saved. Throws if there may be something that can't be read right now.
  func read() throws -> Data? {
    var found: CFTypeRef?
    let query = item.merging([kSecReturnData: true]) { $1 }
    switch SecItemCopyMatching(query as CFDictionary, &found) {
    case errSecSuccess: return found as? Data
    case errSecItemNotFound: return nil
    default: throw LinkError.storageFailed
    }
  }

  func write(_ data: Data) throws {
    let values: [CFString: Any] = [
      kSecValueData: data,
      // Not only while unlocked, because a push can wake the app on a locked phone.
      kSecAttrAccessible: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
    ]
    var status = SecItemUpdate(item as CFDictionary, values as CFDictionary)
    if status == errSecItemNotFound {
      status = SecItemAdd(item.merging(values) { $1 } as CFDictionary, nil)
    }
    guard status == errSecSuccess else { throw LinkError.storageFailed }
  }

  func delete() throws {
    let status = SecItemDelete(item as CFDictionary)
    guard status == errSecSuccess || status == errSecItemNotFound else {
      throw LinkError.storageFailed
    }
  }
}
