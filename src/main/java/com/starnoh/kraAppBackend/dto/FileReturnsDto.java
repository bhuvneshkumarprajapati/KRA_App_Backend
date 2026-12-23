package com.starnoh.kraAppBackend.dto;

import com.fasterxml.jackson.annotation.JsonSetter;

public class FileReturnsDto {
    private String taxPayerPIN;
    private String year;

    public String getTaxPayerPIN() {
        return taxPayerPIN;
    }

    // Prevent JSON numbers and booleans from being coerced into PIN strings.
    @JsonSetter("taxPayerPIN")
    private void readPin(Object input) {
        setTaxPayerPIN(input instanceof String pin ? pin : null);
    }

    public void setTaxPayerPIN(String taxPayerPIN) {
        this.taxPayerPIN = taxPayerPIN;
    }

    public String getYear() {
        return year;
    }

    public void setYear(String year) {
        this.year = year;
    }
}
