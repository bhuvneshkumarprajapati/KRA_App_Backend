package com.starnoh.kraAppBackend.dto;

import com.fasterxml.jackson.annotation.JsonSetter;

public class FileReturnsDto {
    private String taxPayerPIN;
    private String year;
    private boolean pinProvided;
    private boolean yearProvided;

    public String getTaxPayerPIN() {
        return taxPayerPIN;
    }

    // Prevent JSON numbers and booleans from being coerced into PIN strings.
    @JsonSetter("taxPayerPIN")
    private void readPin(Object input) {
        if (pinProvided) throw new IllegalArgumentException("Duplicate taxpayer PIN field");
        pinProvided = true;
        setTaxPayerPIN(input instanceof String pin ? pin : null);
    }

    public void setTaxPayerPIN(String taxPayerPIN) {
        this.taxPayerPIN = taxPayerPIN;
    }

    public String getYear() {
        return year;
    }

    @JsonSetter("year")
    private void readYear(String input) {
        if (yearProvided) throw new IllegalArgumentException("Duplicate filing year field");
        yearProvided = true;
        setYear(input);
    }

    public void setYear(String year) {
        this.year = year;
    }
}
