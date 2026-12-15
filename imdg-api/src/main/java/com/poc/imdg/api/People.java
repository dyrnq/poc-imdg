package com.poc.imdg.api;

/** Fixed sample data so that every probe and both products see the same thing. */
public final class People {

    /** City that exactly one in five seeded people lives in. */
    public static final String BEIJING = "Beijing";

    private People() {
    }

    /**
     * Replaces the object cache with {@code count} people; ids are {@code p0 .. p(count-1)}.
     *
     * @return how many of them live in {@link #BEIJING}
     */
    public static int seed(ImdgClient client, int count) {
        client.clearObjects();
        int beijing = 0;
        for (int i = 0; i < count; i++) {
            String id = "p" + i;
            String city = i % 5 == 0 ? BEIJING : "Shanghai";
            if (i % 5 == 0) {
                beijing++;
            }
            client.putObject(id, new Person(id, "name-" + i, city, 20 + i % 40));
        }
        return beijing;
    }
}
