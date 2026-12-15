package com.poc.imdg.api;

import java.io.Serializable;

/**
 * Sample POJO used by the object cache, the query tests and the serialisation checks.
 * Deliberately plain: both products must store it with their default Java marshalling.
 */
public class Person implements Serializable {

    private static final long serialVersionUID = 1L;

    private String id;
    private String name;
    private String city;
    private int age;

    public Person() {
    }

    public Person(String id, String name, String city, int age) {
        this.id = id;
        this.name = name;
        this.city = city;
        this.age = age;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getCity() {
        return city;
    }

    public void setCity(String city) {
        this.city = city;
    }

    public int getAge() {
        return age;
    }

    public void setAge(int age) {
        this.age = age;
    }

    @Override
    public String toString() {
        return "Person{id='" + id + "', name='" + name + "', city='" + city + "', age=" + age + '}';
    }
}
