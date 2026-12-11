# Configure the storage record cache

Each database storage maintains a cache of record versions and types.
A cache keeps this information in memory.
Database sessions do not read from this cache.

## Options

| Key | Type | Default | Meaning |
|---|---|---|---|
| `youtrackdb.storage.recordCache.enabled` | Boolean | `true` | Set to `false` to turn off the cache. |
| `youtrackdb.storage.recordCache.maxWeight` | Long | `268435456` bytes (256 mebibytes) | Approximate maximum weight for one storage, in bytes. Weight estimates the memory that the cache uses. |
| `youtrackdb.storage.recordCache.expirySeconds` | Long | `600` seconds (10 minutes) | Time that a cache item can stay in the cache after its last store. |

Both numeric values must be zero or greater. A negative or invalid value leaves the cache off.
Zero weight gives the cache no room for items. With zero expiry, items expire immediately.
Use `enabled=false` to turn off the cache.

The expiry applies to entries and to markers.
A marker reserves a place for a record while a read fetches it.
A quick replacement can keep the previous store time.
The replacement can then expire up to one second early.
An idle storage also releases expired items.

## Which value applies

YouTrackDB uses the first available value in this order:

1. A property saved in the database storage.
2. A value in the configuration that opens or creates the database storage.
3. The global value for the Java process, or the built-in default if you did not set one.

## Set a value

- **Java process:** Add `-Dyoutrackdb.storage.recordCache.enabled=false` to the Java startup options.
- **Embedded instance:** Pass a configuration with the full key to `YourTracks.instance(path, configuration)`:

  ```java
  var configuration = new org.apache.commons.configuration2.BaseConfiguration();
  configuration.setProperty("youtrackdb.storage.recordCache.enabled", false);
  var databases = YourTracks.instance(path, configuration);
  ```

- **Saved property:** A new storage has no saved value for these options.
  Only internal code can set or remove a saved value.
  The public application programming interface (API) and the query language cannot set or remove it.
  Use the Java process options or the embedded instance configuration to configure the cache.

A changed setting takes effect the next time YouTrackDB opens the storage.
Opening another session on the same open storage does not apply the change.
