package com.shaforostoff.dcimsort.work;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.util.HashMap;
import java.util.Map;

public class OrganizeJournalTest {

    private final Map<Long, String> inserts = new HashMap<>();
    private final Map<Long, String[]> inPlace = new HashMap<>();

    private void replay(String journal) throws IOException {
        OrganizeJournal.replay(new BufferedReader(new StringReader(journal)), inserts, inPlace);
    }

    @Test
    public void insertFallbackRolledBackAfterCKeepsTheOverwriteOpen() throws IOException {
        // Overwrite damaged the original, the fallback copy was published (C) and then deleted
        // again because the original could not be removed: only the redo file is left.
        replay("O\t7\tcontent://media/external/images/media/7\tDCIM/Camera/\tIMG.webp\timage/webp\n"
                + "B\t7\tcontent://media/external/images/media/99\n"
                + "C\t7\n");
        assertTrue(inserts.isEmpty());
        assertEquals("IMG.webp", inPlace.get(7L)[4]);
    }

    @Test
    public void finishedEntriesCloseAndATornLastLineIsIgnored() throws IOException {
        replay("O\t7\tcontent://media/external/images/media/7\tDCIM/Camera/\tIMG.webp\timage/webp\n"
                + "B\t7\tcontent://media/external/images/media/99\n"
                + "C\t7\n"
                + "D\t7\n"
                + "B\t8\tcontent://media/external/images/media/100\n"
                + "X\t8\n"
                + "B\t9\tcontent://media/external/images/media/101\n"
                + "C\t");
        assertTrue(inPlace.isEmpty());
        assertEquals(1, inserts.size());
        assertEquals("content://media/external/images/media/101", inserts.get(9L));
    }
}
