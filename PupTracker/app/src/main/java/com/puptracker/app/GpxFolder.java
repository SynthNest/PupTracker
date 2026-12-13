package com.puptracker.app;

/**
 * Which folder the GPX picker opens in (2.21.1). Android opens "Recent" or the last place any file was picked unless an
 * app names a document to start from, so: the folder the last GPX came from, or Downloads before the first one.
 * Only the folder's document id is kept, on this phone; the app gets no access to the folder itself.
 */
final class GpxFolder {
    static final String STORAGE = "com.android.externalstorage.documents";
    static final String DOWNLOADS = "com.android.providers.downloads.documents";
    static final String FIRST = "primary:Download";
    private static final String RAW = "raw:/storage/emulated/0/";

    private GpxFolder() { }

    /** The folder (a document id of the phone's storage) a picked file is in, or "" when its id doesn't say. */
    static String of(String authority, String docId) {
        if (authority == null || docId == null || docId.length() > 1000) return "";
        if (DOWNLOADS.equals(authority)) return docId.startsWith(RAW) ? parent("primary:" + docId.substring(RAW.length())) : FIRST;
        return STORAGE.equals(authority) ? parent(docId) : "";
    }

    /** "primary:Download/Walks/a.gpx" -> "primary:Download/Walks"; a file in the top folder -> "primary:". */
    private static String parent(String docId) {
        int colon = docId.indexOf(':');
        if (colon <= 0) return "";
        int slash = docId.lastIndexOf('/');
        return slash > colon ? docId.substring(0, slash) : docId.substring(0, colon + 1);
    }
}
