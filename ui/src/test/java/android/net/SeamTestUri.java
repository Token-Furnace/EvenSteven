package android.net;

/**
 * Host-JVM double for the opaque {@code android.net.Uri} the ring seam carries
 * (#20 slice 6 SettingsFamilySeamFakesTest). android.net.Uri is abstract with
 * a package-private constructor whose stub body throws RuntimeException("Stub!"),
 * and the SDK stubs expose no concrete subclass, so no Uri instance can be built
 * on the host JVM. This concrete subclass (same package, so the package-private
 * constructor is visible to the compiler) satisfies the seam's non-null Uri
 * parameter; it is allocated without its constructor via the test's Unsafe
 * stubInstance helper, which skips the Stub!-throwing super constructor. The
 * seam fakes never dereference the uri (importCustomTone records the account
 * key only), so hollow members are safe.
 */
public class SeamTestUri extends Uri {
    @Override
    public boolean isHierarchical() {
        return false;
    }

    @Override
    public boolean isRelative() {
        return false;
    }

    @Override
    public String getScheme() {
        return null;
    }

    @Override
    public String getSchemeSpecificPart() {
        return null;
    }

    @Override
    public String getEncodedSchemeSpecificPart() {
        return null;
    }

    @Override
    public String getAuthority() {
        return null;
    }

    @Override
    public String getEncodedAuthority() {
        return null;
    }

    @Override
    public String getUserInfo() {
        return null;
    }

    @Override
    public String getEncodedUserInfo() {
        return null;
    }

    @Override
    public String getHost() {
        return null;
    }

    @Override
    public int getPort() {
        return -1;
    }

    @Override
    public String getPath() {
        return null;
    }

    @Override
    public String getEncodedPath() {
        return null;
    }

    @Override
    public String getQuery() {
        return null;
    }

    @Override
    public String getEncodedQuery() {
        return null;
    }

    @Override
    public String getFragment() {
        return null;
    }

    @Override
    public String getEncodedFragment() {
        return null;
    }

    @Override
    public java.util.List<String> getPathSegments() {
        return java.util.Collections.emptyList();
    }

    @Override
    public String getLastPathSegment() {
        return null;
    }

    @Override
    public String toString() {
        return "seam-test-uri";
    }

    @Override
    public Uri.Builder buildUpon() {
        return null;
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(android.os.Parcel dest, int flags) {
        // never called by the seam fakes; the Parcel stub cannot be built host-side
    }
}
