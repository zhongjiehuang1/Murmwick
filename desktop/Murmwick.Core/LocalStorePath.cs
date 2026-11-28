using Microsoft.Data.Sqlite;

namespace Murmwick.Core;

public sealed partial class LocalStore
{
    private const string DatabaseName = "murmwick.db";

    public static string ResolveDataDirectory(string applicationData)
    {
        string current = Path.Combine(applicationData, "Murmwick");
        if (Directory.Exists(current) || !Directory.Exists(applicationData)) return current;

        string[] previous = Directory.EnumerateDirectories(applicationData)
            .Where(path => !File.GetAttributes(path).HasFlag(FileAttributes.ReparsePoint))
            .Where(path => ApplicationDatabaseFiles(path).Take(1).Any())
            .Take(2).ToArray();
        if (previous.Length == 0) return current;
        if (previous.Length > 1)
            throw new MurmwickException("Multiple Murmwick data folders were found. Choose which folder to keep before opening the workspace.");

        try { Directory.Move(previous[0], current); }
        catch (IOException) when (Directory.Exists(current) && !Directory.Exists(previous[0])) { }
        return current;
    }

    private static string ResolveDatabasePath(string directory)
    {
        string current = Path.Combine(directory, DatabaseName);
        if (File.Exists(current)) return current;

        string[] candidates = ApplicationDatabaseFiles(directory).Take(2).ToArray();
        if (candidates.Length == 0) return current;
        if (candidates.Length > 1)
            throw new MurmwickException("Multiple local workspace databases were found. Choose which database to keep before opening the workspace.");

        string old = candidates[0];
        using (var connection = OpenForMigration(old, SqliteOpenMode.ReadWrite))
        using (var check = connection.CreateCommand())
        {
            check.CommandText = "PRAGMA wal_checkpoint(TRUNCATE)";
            using var result = check.ExecuteReader();
            if (!result.Read() || result.GetInt64(0) != 0)
                throw new MurmwickException("Close other Murmwick processes before opening the workspace.");
        }
        if (File.Exists(old + "-wal") || File.Exists(old + "-shm") || File.Exists(old + "-journal"))
            throw new MurmwickException("Close other Murmwick processes before opening the workspace.");
        try { File.Move(old, current); }
        catch (IOException) when (File.Exists(current) && !File.Exists(old)) { }
        return current;
    }

    private static IEnumerable<string> ApplicationDatabaseFiles(string directory)
    {
        string[] files;
        try { files = Directory.GetFiles(directory, "*.db"); }
        catch (UnauthorizedAccessException) { yield break; }
        foreach (string path in files)
        {
            if (!File.GetAttributes(path).HasFlag(FileAttributes.ReparsePoint) && HasApplicationSchema(path))
                yield return path;
        }
    }

    private static bool HasApplicationSchema(string path)
    {
        try
        {
            using var connection = OpenForMigration(path, SqliteOpenMode.ReadOnly);
            using var query = connection.CreateCommand();
            query.CommandText = "PRAGMA user_version";
            if (query.ExecuteScalar() is not long version || version is < 1 or > 9) return false;
            query.CommandText = """
                SELECT COUNT(*) FROM sqlite_schema
                WHERE type = 'table' AND name IN ('preferences', 'conversations', 'turns')
                """;
            return (long)query.ExecuteScalar()! == 3;
        }
        catch (SqliteException)
        {
            return false;
        }
    }

    private static SqliteConnection OpenForMigration(string path, SqliteOpenMode mode)
    {
        var connection = new SqliteConnection(new SqliteConnectionStringBuilder
        {
            DataSource = path, Mode = mode, Pooling = false, DefaultTimeout = 1
        }.ToString());
        try { connection.Open(); }
        catch { connection.Dispose(); throw; }
        return connection;
    }
}
