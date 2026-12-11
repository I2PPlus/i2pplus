package com.mpatric.mp3agic;

/**
 * <p>Accessors for the ID3v1 tag fields, inherited by the
 * ID3v2 tag types.
 */
public interface ID3v1 {

    /**
     * <p>Get ID3v1 version.
     *
     * @return version string
     */
    String getVersion();

    /**
     * <p>Get track number.
     *
     * @return the track number as text, or null when the tag does not carry one
     */
    String getTrack();

    /**
     * <p>Set track number.
     *
     * @param track the track number; only digits are written out, and a null
     *              value downgrades the tag to the ID3v1.0 layout
     */
    void setTrack(String track);

    /**
     * <p>Get artist name.
     *
     * @return artist name
     */
    String getArtist();

    /**
     * <p>Set artist name.
     *
     * @param artist artist name
     */
    void setArtist(String artist);

    /**
     * <p>Get song title.
     *
     * @return the title text, trimmed of the padding an unset field carries
     */
    String getTitle();

    /**
     * <p>Set song title.
     *
     * @param title the title text; anything past 30 bytes is discarded when the
     *              tag is written
     */
    void setTitle(String title);

    /**
     * <p>Get album name.
     *
     * @return album name
     */
    String getAlbum();

    /**
     * <p>Set album name.
     *
     * @param album album name
     */
    void setAlbum(String album);

    /**
     * <p>Get year.
     *
     * @return the release year as text, or null when the tag does not carry one
     */
    String getYear();

    /**
     * <p>Set year.
     *
     * @param year the release year stored in the 4-byte ID3v1 year field
     */
    void setYear(String year);

    /**
     * <p>Get genre number.
     *
     * @return the numeric genre code, which indexes the ID3v1Genres table
     */
    int getGenre();

    /**
     * <p>Set genre number.
     *
     * @param genre the numeric genre code; a code outside the ID3v1Genres table
     *              is written as-is and reads back as an unknown genre
     */
    void setGenre(int genre);

    /**
     * <p>Get genre description.
     *
     * @return the name the genre code maps to, or "Unknown" if the code falls
     *         outside the ID3v1Genres table
     */
    String getGenreDescription();

    /**
     * <p>Get comment.
     *
     * @return the free-text comment, or null when the tag does not carry one
     */
    String getComment();

    /**
     * <p>Set comment.
     *
     * @param comment the free-text comment stored in the ID3v1 comment field
     */
    void setComment(String comment);

    /**
     * <p>Convert ID3v1 tag to byte array.
     *
     * @return byte array representation of the ID3v1 tag
     * @throws NotSupportedException if the operation is not supported
     */
    byte[] toBytes() throws NotSupportedException;
}
